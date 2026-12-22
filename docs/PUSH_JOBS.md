# Push / Sync jobs

Issue #91 introduces a server-owned job model for **Push Files** and **Sync Folder**. APK install remains on the existing path.

## Identity and persistence

A browser creates a job before uploading bytes:

1. `POST /api/push-jobs` allocates an opaque UUIDv4 `job_id` and atomically records the target snapshot in `DATA_DIR/push_jobs.sqlite3`.
2. `POST /api/push-jobs/{job_id}/upload` appends accepted multipart entries to one uncompressed data file in upload order. Publishing the file and its manifest moves the job directly from `uploading` to `ready`.
3. Admin WebSocket `PUSH_FILES {job_id}` enables dispatch. Destination, mode, targets, and artifact data are read from SQLite rather than trusted from a second browser message.

`client_request_id` makes job creation idempotent. The server looks up an existing request **before** live-target preflight, so loss of the first response followed by a device disconnect still returns the original job. The canonical fingerprint sorts targets, normalizes the shared-storage destination, and hashes stable JSON. Reusing an ID with different canonical data returns `409 Conflict`.

The server upgrades Push database schemas 1 and 3 to schema 4 in one transaction.
The new artifact-format column identifies previously published artifacts as ZIP.
The upgrade preserves job IDs, immutable dispatch revisions and Retry links.
The automatic backup covers only the database (`push_jobs.sqlite3.v1.bak` or
`push_jobs.sqlite3.v3.bak` in the data directory). To preserve artifact files too,
stop the server and copy the entire data directory before upgrading.

**Rollback** discards jobs and changes made after the backup. Older servers cannot open schema 4.

1. Stop the server. Move `push_jobs.sqlite3` and any `push_jobs.sqlite3-wal` and
   `push_jobs.sqlite3-shm` files together out of the data directory.
2. Copy the matching pre-upgrade `.bak` file to `push_jobs.sqlite3`. Restore any
   missing ZIPs in `push-artifacts/` from your pre-upgrade copy.
3. Start the older server. It ignores the `push-artifacts/<uuid>/` directories created
   by schema 4. You can remove those directories once rollback is confirmed.

Client rollback has a separate compatibility boundary. A pre-manifest APK can read
durable Push state only when its active command and retained receipts use a format
it understands. If a manifest-format command remains in `files/push-jobs/state.json`,
the older APK preserves the state as unavailable and withholds Push capabilities.
Reinstall a compatible manifest-capable client over the existing app, keeping its
data. After it reconnects, verify that `push_state.status` is `available` and
resolve any interrupted jobs. Do not clear app data or delete the state file.

Before installing a pre-manifest APK, confirm that no manifest command remains
in `active`, `pending_results` or `completed_receipts` and that the server has
no unsettled manifest assignment for this device. A successful job can still
have a retained receipt. The new server requires a manifest-capable client
for all Push and Sync jobs, including retained ZIPs.

## Manifest and data file

New Push Files and Sync Folder jobs require the `push_manifest_v1` capability on every target.
When the server creates a job, it checks the registered capabilities of each target.
If a target needs a client update, job creation returns an update-required error
before upload begins. The error identifies the first target that needs an update.
The browser's selection, relative paths and destination semantics are the same for
a single file, several files and a picked folder.

During upload, the server writes `DATA_DIR/push-work/{job_id}/artifact.part`.
Publication moves the data into
`DATA_DIR/push-artifacts/{artifact_id}/data` and stores `manifest.json` beside
it. Previously published ZIP artifacts remain files at
`DATA_DIR/push-artifacts/{artifact_id}.zip`.

The immutable UTF-8 manifest has the form
`{"version":1,"files":[{"path":"media/a.mp4","size":123,"sha256":"<64 hex digits>"}]}`.
Each entry describes the next `size` bytes in the data file. Zero-length files occupy no stream
bytes. The server rejects path conflicts before reading the conflicting file. It also rejects
paths that would exceed 4,096 UTF-8 bytes or 128 components even after removing the picked
folder, and any file or folder name over 255 UTF-8 bytes, which the headset cannot store. Once all names are known, it strips a shared root if present and checks the final
paths before publication. A path that depends on root stripping can therefore fail at the
end of an upload with multiple roots.

The server limits the total uploaded content to 2 GiB and 5,000 files by default. Set
`MDM_PUSH_MANIFEST_MAX_BYTES` and `MDM_PUSH_MANIFEST_MAX_ENTRIES` to exercise larger transfers.
The server and device both enforce a fixed 16 MiB limit on the serialized manifest and
a maximum of 100,000 entries. Size and count errors report the measured value and limit.

Manifest dispatch adds `artifact_format: "push_manifest_v1"`, `manifest_url` and `manifest_sha256`.
For each manifest GET the server reads the file once, checks its size and SHA-256, and
serves the verified bytes from memory. A missing, oversized or mismatched manifest
returns `404`. Any other error while opening the manifest or checking the data file returns
`503`, so the headset retries instead of ending the job. A data read error after the response
has started closes the connection, and the headset requests the remaining range. Startup recovery and Retry enforce the same
16 MiB read limit and hash check. A read error there does not count as a missing artifact.
The headset checks the exact manifest bytes against the dispatch hash. The data URL carries the
existing assignment lease and serves open-ended byte ranges. Its strong ETag is the quoted
manifest hash. Data responses pass the same status, ETag, `Content-Range` and `Content-Length`
checks as a ZIP download, so a valid range that ends early is continued with another request.
Push retries HTTP 503 responses within the usual no-progress timeout. Only venue maps
use the server's queued response to wait for a transfer slot.
Each file's SHA-256 verifies the data while it is received. The
`artifact_sha256` field is reserved for previously published ZIPs.

The headset writes into job-owned staging on the destination filesystem. When a download is
interrupted, registration reports how many consecutive bytes are present by checking file
types and lengths in manifest order. Resume rejects unexpected paths and symbolic links
in staging. Recovery depends on whether the receiver saved an apply plan. The device
keeps each job's state below
`Download/styly-mdm/.push-tmp/jobs/{job_id}/{attempt}/`. This directory contains
`metadata.json`, the cached `manifest.json`, the `manifest-apply.json` placement
checkpoint, and staged files below `staging/{manifest-relative-path}`.

- **Download Resume.** Before requesting the manifest under the new lease, the receiver
  checks the cached manifest and hashes the staged prefix. It syncs each complete file
  again because matching bytes alone cannot confirm a previous disk sync succeeded.
  It continues the partial file's SHA-256 with the incoming bytes and verifies new files
  as they arrive. It creates and syncs empty files during validation.
- **Placement Resume.** The receiver fetches the manifest and signals `validating` to
  release the transfer slot. No data request is needed. It checks each staged file's
  SHA-256 or, if absent, verifies the destination file instead. It remembers which paths
  it verified at the destination for this execution only. If the cached manifest is
  missing, staging must be empty and every destination file must pass verification.

When a verified manifest cache or a saved apply plan exists, an unexpected HTTP status,
missing or weak ETag, or non-identity encoding on the manifest GET preserves the work
for manual Resume. A changed strong ETag, SHA-256 mismatch, or HTTP 412 still fails the
job. HTTP 404 and 410 still report an unavailable artifact.

Before the applying phase is saved, both a fresh execution and a placement Resume
check every manifest destination path and its ancestors for conflicts. Immediately
before each atomic rename or acceptance of an already placed file, the receiver checks
the verified location again for a regular file of the expected size without following
links. It never substitutes the other location or rereads file contents during
placement. A missing file, a new staged file for an already placed path, or a type or
size mismatch stops Sync before pruning. Other apps must leave staged and already
placed files alone during the operation. A same-size edit after verification can go
undetected on both fresh and resumed jobs.

An invalid apply plan, a file missing from both locations, or a hash mismatch during
placement recovery causes a terminal `apply_recovery_failed`. Sync skips pruning.
Retry can start a new job from the retained artifact.

A directory may contain both versions during placement. After all manifest entries are
placed, Sync records each destination file's size and non-symlink `fileKey`, plus
`fileKey` values for manifest directories. Pruning protects entries by file identity,
regardless of path spelling. The scan must find each protected identity exactly
once before deletion starts. A missing or ambiguous entry, wrong type or size,
changed identity, or unavailable `fileKey` fails Sync without pruning.
Before each batch of up to 256 files, it saves the running total and the paths in that batch. On Resume, it
checks which of those paths are still present to avoid counting them twice. Only a fresh
destination scan selects files to remove. Empty directories do not count as deleted files.
Per-device Resume, Retry and Cancel still use the job identities described below. Retry reuses
the original artifact.

## Resumable artifact transfer

After a server upgrade, current APKs can receive a previously published ZIP through
dispatch, Resume or Retry. Those jobs and venue maps retain their single-file download
and SHA-256 checks. Venue maps remain in the map library and go to PICO import after
validation.

Published artifacts are immutable. For both Push formats, garbage collection first
commits a tombstone (`retention_state='deleted'`) in SQLite. The artifact ID and URL
cannot be reused. Downloads and Retry are blocked even if the bytes remain on disk.
The server then removes the ZIP file or manifest directory outside the database worker.
It logs failures and retries cleanup on later GC runs, including after a restart.

Job-v1 commands carry an immutable per-device `revision`, `artifact_id`, absolute
URL, exact size, format-specific checksum and ETag. The aggregate job revision may continue to
advance; the dispatch revision remains fixed for one `(job_id, device_id,
attempt)` and is the exact identity used when authorizing a resume. Every Push
job target must advertise `push_job_id_v1`, `push_resume_v1` and `push_manifest_v1`, whatever the
artifact size; there is no non-resumable fallback. Job creation rejects other
targets, and dispatch rechecks the live session, failing the assignment with
`capability_changed_before_dispatch` if it no longer qualifies. A device on an
older APK must take the client self-update before it can receive Push/Sync jobs.
The supported headset is PICO 4 Ultra Enterprise. Identity-less live Push commands
are rejected; the obsolete `/api/bundles` upload returns HTTP 410 and `/bundles/`
is no longer served. Use the job creation/upload/dispatch API.
This is a breaking API change for external scripts: create a job through
`POST /api/push-jobs`, upload to its returned `upload_url`, then dispatch
`PUSH_FILES` with the resulting `job_id`.

Each job-v1 artifact URL includes a random, in-memory `lease` token scoped to its
exact assignment. The server accepts the URL only while that assignment owns a
transfer slot. A missing, stale, or revoked token returns `409` with
`X-Push-Lease-Status: revoked`; the client keeps its validated partial and reports
interrupted work for manual Resume. Resume issues a new URL and token. The token is
not restored after a server restart, so the old URL is rejected and a partial
download must be manually resumed after the device reports the revoked lease.
If a device reconnects with the same live token while its earlier HTTP handler
is still open, the newer request aborts and replaces that handler. It can then
continue with a Range request under the same assignment and transfer slot.

For retained ZIP jobs the client keeps job-owned state below
`Download/styly-mdm/.push-tmp/jobs/{job_id}/{attempt}/`:

- `artifact.part` is the only authoritative byte offset;
- atomically replaced `metadata.json` binds that file to the job, attempt,
  dispatch revision, artifact ID, size, SHA-256, and strong ETag from the
  command. It does not store the URL: that is a replaceable locator taken from
  each exact server authorization, so a server authority change does not
  invalidate the artifact;
- `artifact.zip` appears only after exact-size and SHA-256 verification.

Unknown, malformed, or mismatched metadata is never appended to. Expired
interrupted ownership is rejected by the coordinator before starting a worker. A
validated partial of `0 < N < artifact_size` bytes is requested with `Range: bytes=N-`,
`If-Match: <strong-etag>`, and `Accept-Encoding: identity`.
If a metadata-bound partial already has the exact artifact size, the worker enters
validation and verifies its SHA-256 locally without an HTTP request or download
deadline. A matching file is atomically renamed and reused; a hash mismatch removes
the partial and its metadata before extraction or destination apply. If an HTTP I/O
failure or idle expiry occurs after all bytes were durably written, the same local
validation can finish without another request or a new operator Resume. Incomplete interrupted
ownership still requires an exact operator-authorized Resume, and dispatch still
acquires a transfer slot and issues a lease. The validating phase releases that slot
before the whole-file hash begins, just as it does after an HTTP download.

The job-v1 artifact endpoint supports only open-ended `Range: bytes=N-` requests
and an exact ETag in `If-Match`. A missing `If-Match` still permits a full request;
wildcard, weak, and multiple validators fail with `412`. Unsupported Range syntax,
including suffix and bounded ranges, is ignored and returns the whole artifact with
`200`; an unsatisfiable open-ended range returns `416`. This is a dedicated endpoint
for the matching client version, not a general-purpose range service.

Registration and reconciliation report a nonzero `validated_offset` only when
the same worker metadata checks accept the partial identity and its length is
within the expected artifact size. This is a resume
offset, not a completed SHA-256 verification. The server sends unencoded bytes
without a `Content-Encoding` header; an explicit `Content-Encoding: identity`
is also accepted as an unencoded response.

Retained ZIP downloads require exact size, whole-file SHA-256, and strong ETag metadata.
Partial-file deletion is decided in the worker, before terminal state persistence:
retryable failures, unavailable artifacts, revoked leases, and storage failures
with a validated prefix retain their bytes. A definitive response identity failure discards
the partial; a final SHA mismatch also invalidates job metadata.
The coordinator keeps interrupted ownership and its bytes for manual Resume.
`artifact_unavailable` is instead a terminal failure: its bytes survive only until
the terminal result is saved, then the coordinator deletes the attempt directory.
If saving the result fails, cleanup waits for durable recovery.

`validated_offset` is reconciliation state, not live console byte progress.
Live byte reporting and monotonic displayed progress across an ignored-Range full
restart remain part of Issue #85; the worker currently exposes no progress callback.

The worker's `FailurePolicy` uses an explicit recovery choice:
`RetryWithinDeadline`, `AwaitOperatorResume`, or `TerminalFailure`. Every download
exception uses that policy; exception wrapping does not bypass the retry decision.
Partial retention and the reported interruption reason are separate policy fields.

Response handling is fail-closed:

- `206` is appended only when ETag, `Content-Range`, total size, and
  `Content-Length` describe a range starting at the requested offset, with its
  inclusive end strictly below the total size. A shorter valid range may be
  continued; a non-identity content encoding is rejected before writing;
- `200` is never appended; with the same validator it replaces the partial from
  byte zero;
- `412` is an artifact-identity failure;
- `416` is always rejected because HTTP requests start from an incomplete local
  artifact; the validated partial is retained for manual Resume. Complete partials
  take the local validation path above;
- `404` and `410` are explicit artifact-unavailable failures;
- `409` with `X-Push-Lease-Status: revoked` ends this attempt as interrupted,
  preserving the validated partial for manual Resume;
- any other status fails a fresh download with `download_failed`; on a resume it
  says nothing about the stored bytes, so the attempt ends as interrupted
  (`download_interrupted`) and keeps the validated partial for manual Resume;
- transient I/O, `408`, `429`, and 5xx failures keep validated partial bytes and
  retry with bounded 1/2/4/8-second backoff while the 60-second no-progress
  window remains open. A retry that received artifact bytes starts the backoff over.
  Only received artifact bytes reset this monotonic deadline;
  connection establishment and response headers do not. Blocked HTTP operations
  are cancelled when the window expires. Management WebSocket loss alone does not
  stop a download that is still making progress.
- If the client cannot clear stale work, read a staged or placed file for hashing
  on Resume, or write or sync a local file, it reports `storage_write_failed`
  without retrying the network request. A positive validated offset allows manual
  Resume. So does a temporary error reading the local resume records or file attributes,
  even though the reported offset is then `0`. Otherwise the attempt fails.

The client deadline measures bytes received and saved on the device. The server
measures bytes successfully written to the HTTP response. These clocks can differ
because of buffering.

If neither acceptance nor a GET arrives within 60 seconds of lease issuance, the
server revokes the lease and releases the slot. For manifest jobs, acceptance starts
the preparation window for local staging checks and the first full manifest GET
(`MDM_PUSH_RECONCILIATION_TIMEOUT`, 1,800 seconds by default). If the GET arrives
first, its start time applies until acceptance arrives. If the device's WebSocket stays
closed for 60 seconds during preparation, the server revokes the lease and releases the
slot, and the job needs a manual Resume. Reconnecting sooner restores what is left of
the original window. A successful full GET starts
the 60-second data idle timer. Fetching the manifest again does not reset it. Each
successful data write starts or resets that timer, even if the first write races
the end of the manifest request.

For retained ZIPs, after command acceptance the server allows 60 seconds for
the first HTTP GET, including acceptance confirmed by late ACK, reconciliation,
registration, or a matching busy response. That first GET starts a separate 60-second progress window;
only successful HTTP writes renew it. Duplicate acceptance and reconnects do not
reset either window. After 60 seconds without progress, it revokes the URL, aborts and awaits
the matching HTTP handler, then releases that assignment's slot. A healthy transfer
can continue beyond the previous 600-second timeout. Once revoked, the old URL cannot
reconnect without a new operator-authorized Resume, so it cannot restart outside the
slot limit. The accepted-work reconciliation deadline defers while this exact
HTTP lease is live; the watchdog owns stalled-stream recovery. APK installation
retains its existing timeout behavior.

If no artifact bytes arrive for 60 seconds, a resumable client persists interrupted
ownership with `reason: download_interrupted` instead of creating a terminal
receipt or deleting the partial. It includes that reason in reconciliation and
registration reports. The server validates the exact assignment, atomically
requeues it with per-device `queue_reason: download_interrupted`. This generic reason
also covers a resumed response rejected before writing, without implying that
network retries occurred. When the client reports `server_lease_revoked` or
`storage_write_failed`, the server maps it to the same
per-device manual Resume gate. For an exact manifest assignment, a `storage_write_failed`
interruption also reaches this gate during `validating` or `applying`. The device can
report a failed empty-file sync or apply record write while still connected.
A delayed report preserves a still-unconsumed
operator Resume grant, including these transfer-interruption reasons. Dispatch
claim, accepted progress, or active reconciliation consumes the grant; disconnect
withdraws it. A later interruption requires another Resume.
The console exposes **Resume** while the job's dispatch gate remains enabled.
Only that assignment waits for authorization; other queued and running devices continue.
Reconnect and duplicate reports cannot clear this manual requirement.
Resume authorizes a fresh 60-second no-progress window with the same identity and offset.
Download completion ends this timer; validation and destination apply may continue
without the management connection. Application restart requires manual Resume
(`client_restarted`) instead of granting a fresh automatic recovery window.
Repeated reports while queued, waiting for a slot, or dispatching are no-ops:
they neither re-pause the job nor release the replacement transfer slot.

Deploy the server and matching client update together. This rollout assumes there is
no active Push/Sync transfer on the old APK; old unscoped job-v1 artifact URLs are
intentionally invalid after cutover. No compatibility machinery is kept for an
in-flight old job-v1 download. APK installation is unchanged. Cancellation intent is
stored in the [Push database](#identity-and-persistence) and requires no new
device WebSocket message type.

Malformed response headers rejected before writing do not invalidate an existing
partial: the client retains it and waits for manual Resume. A changed strong ETag
or failed artifact integrity check still rejects the artifact.

For retained ZIPs, extraction and destination apply start only after size and SHA-256 verification
and an atomic local rename. A hash mismatch removes the untrusted partial. The
client hashes bytes as they are written, so an uninterrupted download is not read
again for verification. A resume in a new execution never rereads its kept prefix
before or during the HTTP transfer, because the server's 60-second lease idle timer
is already running; it hashes the whole file once after `PUSH_PHASE validating`.

On process or device restart, the client retains a valid interrupted Issue #94 job-v1
record and reports its exact artifact, dispatch revision, attempt, and local
offset during registration/reconciliation. The server requeues it only when that
evidence matches a job-v1 assignment with an immutable dispatch revision, an
authorized dispatch gate, and no pending cancellation. Dispatch admission requires
the required Push capabilities; resume does not parse historical
capability snapshots or repeat the session capability check. New dispatches no
longer write capability snapshots; the nullable database column and historical
values remain for schema compatibility. Restarted work also
waits for manual Resume before the server sends
a fresh `EXECUTE_PUSH_FILES` authorization. The client
never resumes, extracts, or applies stale partial work merely because it exists.
If an interrupted report supplies a cleanup identity but cannot be authorized, the server sends
`PUSH_RESUME_REJECTED`; the client durably releases only that exact interrupted
identity, removes its owned work, and confirms `absent`. A verified
`artifact.zip` surviving a restart is hash-checked and reused without network
transfer.

Registration-time cleanup instructions follow `REGISTERED` and canonical socket
readiness. Unknown interrupted work remains fenced until a matching `absent`
report confirms cleanup, including the artifact ID when recorded in the fence.
Automatic reconciliation of still-interrupted work retries the rejection; interruption
alone does not authorize the server to release that ownership.

Push runs only between a server and client of the same version; a newer server
only updates an older client's APK. The client therefore rejects a live job-v1
command without `artifact_url`, a positive `revision`, and a strong `artifact_etag`
as malformed, and compares replays by exact execution fields. Job-v1 commands no
longer duplicate `artifact_url` as `bundle_url`. Live identity-less commands are
rejected. A live command that still carries `bundle_url` without `artifact_etag` comes
from a server older than the client (v0.7.x and earlier); the client rejects it with
reason `version_mismatch` and a detail telling the operator to update the server,
instead of `malformed_command`. Saved job-v1 commands also require
`artifact_url`, which the released Issue #91 client (v0.6.0) already persisted.
Durable state written by that client still loads: its active work, which has no revision, closes as
`client_restarted` instead of resuming, and its receipts still answer result
acknowledgements and reconciliation. Historical standalone receipts remain
readable and replayable; they do not enable new standalone execution.

Interrupted client ownership expires after 24 hours of cumulative device powered-on
time from the first interruption, including deep sleep. The coordinator stores a
remaining budget, `Settings.Global.BOOT_COUNT`, and an `elapsedRealtime()` anchor
in its atomic state file. Within the same boot, elapsed time includes client process
downtime. A new boot resumes the last saved budget at client startup; power-off time
and uncheckpointed time from the previous boot are not counted. Device wall-clock
changes do not affect this budget. Resume consumes the existing budget without
resetting it; an executing worker is allowed to finish and is not aborted by expiry.

One replaceable actor timer checkpoints a retained budget every five minutes and
checks interrupted expiry sooner when due. Durable state changes also checkpoint
the budget. A context-registered `ACTION_SHUTDOWN` receiver makes a bounded final
save attempt through the same actor before a normal shutdown completes. If the
client is stopped, the CPU is asleep, storage fails, or power is lost, the last
checkpoint remains authoritative and retention can extend beyond 24 hours of
actual powered-on time. Five minutes is the normal checkpoint interval, not a
hard maximum extension. No wakeup alarm or wake lock is used for retention.

Command acceptance, registration, and reconciliation recheck interrupted expiry
in case the timer was delayed during sleep. Failed expiry persistence retains
ownership and is retried after 60 seconds; successful persistence precedes release
and cleanup. Completed-receipt age and display timestamps still use wall-clock time.
At expiry the client durably records `resume_expired`,
releases its local execution gate, removes the exact job-owned work, and replays
the terminal result when registered. The server remains authoritative for its
canonical assignment until that exact result or later reconciliation is received.
An expired resumed assignment can settle while still queued; it does not require
another download dispatch to release server ownership.
Durable-state load diagnostics never log exception text or causes, which can contain
stored artifact URLs and lease credentials. Corrupt-state reset notices use fixed
safe detail text for server logs and admin notifications.
General startup/periodic removal of unreferenced files belongs to Issue #92.
Server restart rebuilds artifact-retention references from durable job/device rows
before cleanup, so queued, active, reconciling, and resumable assignments keep their
artifact bytes. HTTP leases follow the restart behavior described above.

## Operator controls

Reconciliation is automatic. Each connected execution is checked immediately, then
retried after 1, 2, 4, and 8 seconds while canonical state still requires evidence.
After an additional 8-second response window, checking stops and the console shows
**Unable to confirm device status**. It sends no further periodic probes for that
connection/execution. A disconnect or unavailable durable Push state stops the
cycle; reconnect or restored state allows a fresh cycle. Offline rows show
**Waiting for device to reconnect**. Exact terminal/absence evidence can resolve a
wait even after the probe budget is exhausted. An interrupted cleanup response
keeps the cycle alive until exact absence confirms release. This includes
dispatched work cancelled while queued for manual Resume. A stalled transfer
starts checking after its HTTP lease and waiter are released. Offline rows with
an unresolved fence continue to show reconnect wait after the live probe ends.

The probe budget does not change durable acceptance/reconciliation deadlines,
lease ownership, fences, cancellation, or manual Resume gates. No unanswered check
is evidence that a worker stopped. The transient admin-only
`PUSH_RECONCILIATION_STATE` and initial `PUSH_JOBS_SNAPSHOT.reconciliation` carry
independently revisioned full probe snapshots (`revision`, `devices` with
`device_id`, `job_id`, `attempt`, `artifact_id`, `status: checking|unavailable`).
These optional fields require no client APK or database migration; older consoles
ignore them. There is no Reconcile button in the console.

- **Offline devices never start queued work by reconnecting.** Job creation and
  Retry accept only online targets, and the initial dispatch of a
  job skips any target that went offline while the job was uploading. When a
  device disconnects, or is offline when its queue turn arrives, its queued or
  slot-waiting work in a dispatch-enabled job is settled at once
  (`settle_offline_before_dispatch`): never-dispatched work fails with
  `device_offline_before_dispatch` (the operator can Retry it), while an assignment
  that was already dispatched and waits to resume returns to a manual
  `device_offline` wait (**Resume required**), keeping its identity and the device's
  validated partial. The same disconnect also withdraws authority that applied
  only while the device stayed connected: a pending Resume on a reconciling
  assignment returns to the `device_offline` wait, and a lost acceptance is no
  longer replayable. Interrupted evidence reported later never authorizes dispatch
  by itself; only a Resume that is still pending does. Existing manual waits and
  pending cancellations are unchanged. Work the device has already accepted
  (downloading, validating, applying) is not stopped by a management WebSocket
  disconnect.
- **Resume** is available only for online devices and retains the validated partial.
  It clears current per-device retry-exhaustion waits and reopens a restart-paused
  dispatch gate. It does not rerun terminal failures, reset the first interruption
  timestamp, or authorize new interruptions reported after the action. Reconnecting
  never grants Resume permission. For storage failures, repair/free device storage first.
- Each Progress cell shows delivery context and state beside a right-aligned,
  vertically centered Resume / Retry / Cancel control column. Needs attention has
  one selected-device toolbar with the same actions; no job cards or job-wide Retry.
  With no selection all toolbar actions are disabled. Both row and selected actions
  send explicit `target_devices` for the displayed assignment only; an ineligible
  selection never falls back to all devices or hidden older assignments.
  After active/queued work, the newest remaining retryable candidate is shown
  before terminal history, so failures at other destinations remain reachable.
  Accepted targets leave the selection; rejected targets remain selected. Selection
  otherwise survives updates until cleared or the operator leaves Needs attention.
  Shift-click changes the inclusive displayed range using an independent anchor;
  a missing anchor makes the clicked row the new anchor. Provisional connection
  checkboxes remain independent. Resuming one device keeps every other paused
  device behind its own Resume gate.
- **Cancel** finishes a never-dispatched queued target immediately on the server
  when a running/reconciling job requires Resume, including offline targets after
  server restart. It records `failed/cancelled` without a pending cancellation or
  device command; no client owns that assignment. Cancelling the final unfinished
  target terminalizes the job and allows normal artifact expiry.
  For terminal `failed`/`interrupted`, or `unconfirmed` without its own fence,
  Cancel withdraws that device's Retry candidate using `cancel_requested_at`.
  Without a Retry candidate (including unpublished, expired, or superseded history),
  terminal history has no Cancel action.
  The recorded state, failure, result, and terminal time remain intact; no device
  command is needed. Successful or already-retried targets cannot be withdrawn.
  For dispatched paused or unresolved work, Cancel persists an operator
  cancellation request, including offline status-confirmation waits. It revokes a still-active
  HTTP lease and stops its stream even when the management WebSocket is offline.
  An online active worker is not directly cancellable. Cancellation of its own
  execution leaves Needs attention and remains visible in Devices. A different or
  opaque execution fence keeps the device visible with its unresolved status, even
  after withdrawing a Retry candidate. Fenced ownership takes display priority over
  other queued work or candidate history. Ownership and
  fences remain until exact absence or a terminal result confirms release; the next
  job for that device cannot start earlier. For an online device, Cancel sends an
  exact `PUSH_RECONCILE_REQUEST` for unresolved ownership: a client that no
  longer holds the identity answers `absent`, which confirms the cancellation at
  once. When the client reports interrupted work, the server sends the existing
  `PUSH_RESUME_REJECTED` with exact identity to discard it. Reconnection never authorizes a cancelled assignment. Already-applied files
  are not rolled back. Work already received and validating on an offline device
  may finish before cancellation is observed. Individual and selected **Cancel**
  ask for confirmation with the affected device count. Only
  dispatched assignments with `push_resume_v1` can use client-confirmed cancellation;
  the snapshot exposes this as `resume_supported`. Never-dispatched paused targets
  can have `cancellable: true` while `resume_supported: false`.
- Resume and Cancel requests carry an opaque `request_id`; acknowledgements and
  operation errors echo it with `job_id`, `action`, and `target_devices`.
  `target_devices` in the response identifies the requested set, even when Resume
  excludes targets that became offline. Request IDs correlate responses, not
  durable idempotency keys. Resume returns `accepted_devices` after filtering live
  targets, including when resuming an uploaded ready job. The console clears only
  those requested IDs on the correlated acknowledgement, regardless of snapshot
  arrival order. Counts and canonical state changes cannot identify acceptance;
  without an acknowledgement, pending controls use their bounded timeout/disconnect
  cleanup and selection is retained. Cancel returns `accepted_devices` and
  `rejected_devices` (device ID to rejection reason). All accepted targets produce
  `PUSH_JOB_ACTION_SENT` with `status: accepted`; mixed results use `status: partial`.
  All rejected targets produce one correlated `ERROR` with `status: rejected` and
  no success acknowledgement. Acceptance records intent, not client cleanup
  completion. Lost acknowledgement delivery never rolls back that intent.
  Unexpected server errors also echo correlation fields, but omit outcome status
  and device outcomes because changes may already have committed. They ask the
  operator to refresh job state before retrying. The console matches request ID,
  job, action, and socket; target sets, counts, or a single pending action are not
  sufficient evidence. The server still accepts requests from scripts without IDs.
- Each snapshot assignment carries server-computed action flags from
  `push_jobs.assignment_actions`: `manual_wait` (a per-device wait for Resume),
  `resume_required`, `cancellable` (the same rule `CANCEL_PUSH_JOB` enforces), and
  `retryable` (the rule `RETRY_PUSH_DEVICES` enforces before its online check).
  The console adds live connectivity and pending-request gates: Resume/Retry
  require an online device; reconciling assignments are cancellable only while
  the device is offline. Targets already moved to a retry job expose no Resume/Retry/Cancel actions;
  a remaining device fence still keeps the device in Needs attention.
- **Retry** creates and dispatches a new internal job for selected online `failed`,
  `interrupted`, and `unconfirmed` targets, excluding `failure_code: cancelled`.
  A target is also excluded when a later job for the same device was dispatched
  or is still pending at the same destination, an ancestor, or a descendant:
  retrying the older artifact would overwrite newer content (and, for Sync,
  delete it). Comparisons use canonical paths and directory boundaries, so
  `/content` and `/content2` remain independent. Online means a live session that
  advertises the Push job capabilities with available Push state; a target that
  disconnects before the retry job is enabled is settled like any offline target.
  It reuses the immutable artifact without upload and leaves success records and
  device fences intact. Offline targets are skipped and stay eligible for a later
  Retry; the request fails when no eligible target is online. Fenced targets wait
  for evidence that the previous worker is gone. Expired/missing artifacts require
  a new upload. Required nonempty `target_devices` restricts the operation to that
  source job's explicitly selected devices. The request fingerprint includes the
  source job and sorted unique target set. Reusing a UUID for another target set
  is rejected. The new `RETRY_PUSH_DEVICES` admin message replaces the retired
  job-wide `RETRY_FAILED_PUSH_JOB`. The new server rejects the retired message;
  an old server does not recognize the new one, so mixed versions cannot silently
  expand the target scope. Restart the server and reload consoles when upgrading.
  Missing targets are rejected. Resume/Cancel retain optional targets for scripts;
  no APK, database, or device-protocol migration is needed.
  Retry acknowledgements return the child `job_id`, `source_job_id`,
  `client_request_id`, and actual child `target_devices`. Errors echo the source
  job, client request ID, and requested targets, including unexpected failures.
  The console matches these fields and the owning socket, or the canonical child
  snapshot's client request ID; an uncorrelated response cannot settle Retry.
  The request UUID makes replay idempotent: a repeated request returns
  the existing retry job without enabling dispatch or clearing manual waits. A ready
  retry job whose initial dispatch did not complete needs explicit dispatch/Resume.
  Shared artifact retention
  is measured from the latest referencing terminal job, with active leases preserved.
  A target already included in a retry job is excluded from the original job's
  retry actions. An unconfirmed target with a remaining fence stays in Needs
  attention until canonical evidence clears that fence. The device
  then shows its queued retry job. History remains; any new failure belongs to the retry job.
- Offline task cells show **Job pending · offline** or **Resume required**,
  rather than claiming active pushing. Reconciliation
  shows **Awaiting status confirmation**, with **offline** appended when disconnected;
  unconfirmed outcomes show **Status unknown**. This is distinct from job history.
  Canonical devices needing operator attention also appear in **Needs attention**
  while remaining in **Devices**. This list is derived from current job state and
  disappears as action requirements clear; confirmed cancellation and success do
  not leave stale entries. These registered devices are separate from provisional
  connection rows and never become provisional power-control targets.

`CANCEL_PUSH_JOB` remains an admin action; clients receive the existing exact-identity
`PUSH_RESUME_REJECTED` only after they report interrupted work. Only an `absent`
reconciliation report from the current device owner that carries the exact job,
attempt, and artifact ID confirms cancellation; a missing or mismatched artifact
ID never does.

APK installation is a separate client worker and can overlap Push/Sync when a shared
network slot is available. Reboot does not wait for a transfer slot but requires a
live eligible connection. Neither operation requires this Cancel action.

## Ownership model

Push/Sync uses three independent ownership mechanisms:

- **Device execution ownership** is the coordinator's durable `state.active`, held through validation and apply until the terminal result is persisted. Interrupted ownership also reserves the device until exact Resume authorization or durable settlement; no separate in-memory gate tracks ownership.
- **Global transfer slot** is independent of the device WebSocket. It is released on `PUSH_PHASE validating` before SHA-256, a matching terminal result, or an exact `validating`/`applying` registration after offline download completion. `PUSH_TRANSFER_COMPLETE` remains the post-SHA-256 checkpoint. The [HTTP lease watchdog](#resumable-artifact-transfer) bounds stalled transfers.
- **Persistent device fence** blocks later jobs after an `unconfirmed` outcome until exact evidence proves the old worker is gone.

The transfer registry uses typed keys. A job-v1 slot is addressed by `(job_id, device_id, attempt=1)`; a stale result cannot release a different job's slot. Job-v1 uses the existing server-wide transfer semaphore. APK installation keeps its existing slot handling.

The device queue is ordered by the server-wide monotonic `enqueue_seq`. A later enabled job cannot jump over an older non-terminal queued assignment merely because the older job is still uploading or has its dispatch gate paused. The console therefore keeps every dispatchable `ready`, `running`, or `reconciling` job with a closed gate in a stable attention panel; an uploaded `ready` job can be dispatched with its existing `job_id` even if the original browser send was lost.

## Client capability and durability

New clients register:

```json
{
  "capabilities": ["push_job_id_v1", "push_resume_v1", "push_manifest_v1"],
  "process_instance_id": "<process UUIDv4>",
  "push_state": {"status": "available"},
  "push_runtime": {"active": null}
}
```

`PushJobCoordinator` is owned by `MdmClientApplication`, not by a Service instance. It serializes commands on one actor, permits one active Push/Sync worker, persists active state before `PUSH_JOB_ACCEPTED`, and stores terminal results in an outbox until a matching `PUSH_RESULT_ACK` either accepts the result or marks its rejection as permanent with `retryable: false`. An older server that omits `retryable` is treated as retryable. Completed receipts retain the original command metadata for at most 256 entries and seven days. A missing state file is initialized as an empty state. If durable state cannot be loaded or saved, the coordinator keeps the rest of the MDM client alive but rejects new work with `client_persistence_unavailable`; it never starts a worker, publishes a phase, releases an execution lease, or sends a terminal result whose required state was not persisted.

Registration completion, saved interruptions, and storage recovery use the same replay
path, reading the current durable interrupted ownership and pending results.
An interruption after the REGISTER snapshot but before REGISTERED is therefore
reported once the connection is acknowledged; stale JSON is not queued for replay.

The worker's phase callbacks report observations. Before destination mutation,
The required `beforeApply` callback is an explicit checkpoint: the worker waits for the actor to save
`applying`, and a rejected or failed checkpoint returns
`client_persistence_unavailable` without applying files. Worker outcomes distinguish
terminal results from interrupted ownership; an interruption is never sent as a
terminal result. Execution fingerprints list their fields explicitly; changing the
artifact URL alone still permits exact Resume.
An `applying` record permits destination mutation; it does not prove that mutation
has already occurred. A worker interrupted during the checkpoint cannot apply, and
its terminal failure is serialized after any already-running phase save.

### Durable state recovery

State JSON now carries `state_version: 2`. Existing unversioned and version-1
Issue #91/94 records remain readable. Their wall-clock interruption timestamp cannot
recover a reliable monotonic budget, so resumable active work receives one fresh
24-hour budget during recovery, saved in version 2 before it is exposed. Malformed
version-2 retention data preserves ownership as unavailable. Version-1 readers that
honor the version field preserve version-2 state as unavailable on downgrade; restore
a matching client instead of deleting the state. Historical readers that predate
version validation are not supported for rollback with retained work.
Wire-command validation and stored-command decoding share value invariants while
retaining separate required-field contracts. Only the stored reader accepts
historical commands without current execution identity.
Unsupported future versions are retained as unavailable, never reset.

The client recovers its durable Push state (`files/push-jobs/state.json`) by itself;
there is no operator retry command.

- **Malformed active commands, receipt records, or collections**: the client preserves the entire state
  file and stays unavailable, rather than losing valid active work or deduplication
  evidence. It does not report absence or start another worker. The bounded load
  retries below can recover if the file is repaired or restored; reboot alone does
  not repair malformed records. After retries are exhausted, repair or restore the
  state file and restart the client.
- **Other unparseable state** (malformed JSON): retrying cannot help, so the client
  deletes the file, starts from an empty state, and continues normally. Its next
  REGISTER carries a one-shot notice,
  `push_state: {status: "available", reset: {reason: "corrupt_state_discarded", detail}}`
  (single-line detail, at most 256 characters), cleared once acknowledged. The server
  logs it and broadcasts `PUSH_STATE_RESET` to admin consoles. Only bookkeeping is lost:
  no worker runs before the state is loaded, and job work directories (including
  validated partials and their metadata) are untouched. Work the server still tracks
  settles through normal reconciliation: an assignment awaiting status confirmation
  becomes `interrupted` (`client_state_absent`) and can be retried; a fence is cleared
  by the new process; a manual Resume wait stays and, when resumed, reuses the
  retained partial. A result that was never delivered is reported the same way.
- **Read I/O error at load, or save failure while running** (for example, full
  storage): the client stays unavailable, advertises no Push capabilities, and rejects
  new work with `client_persistence_unavailable`. A runtime transition from available
  to unavailable refreshes registration once so the server and console see the
  failure. A refresh is a REGISTER repeated on the same socket: the server updates
  the live session's capabilities and Push state in place and answers `REGISTERED`
  with the same `session_id`. Closing the socket instead would settle the device's
  queued work as offline. Repeated failures while unavailable do not trigger reconnect loops.
  It retries every 60 seconds, at most
  five times per incident. A retry after a save failure re-saves the in-memory state,
  including a finished worker outcome that could not be saved, and never reloads disk.
  On success the client refreshes its registration on the same socket, so the
  server sees the recovered state, pending cancellations, and runtime report. After five failures it stops until the next app start, which loads again and
  gets five new attempts. The console shows **Push state unavailable** with the remedy:
  free device storage, then use **Reboot**.

An unavailable registration is never authoritative absence evidence: the server keeps
canonical reconciliation and fences untouched, and sends no `PUSH_RECONCILE_REQUEST`,
until the client reports available state. A client that has not loaded its durable
state ignores reconciliation requests instead of answering `absent`.
Job creation for such a target fails with an explanation instead of a capability
error.

A `client_persistence_unavailable` command rejection, including a late response,
returns the assignment to the existing `queued` / `dispatch_paused` manual wait.
The dispatch identity, partial offset, and cancellation intent are preserved;
the exact HTTP lease and transfer slot are released only after that state commits.
This wait has no reconciliation deadline and survives server restart. It blocks
later jobs for the device through the existing queue order. Resume requires
available Push state, and dispatch rechecks availability after slot acquisition
and under the connection-owner lock before sending. Storage recovery alone does
not authorize another download. Pending cancellation still requires exact cleanup
confirmation. Permanent command rejections remain terminal failures.

The worker validates destination paths on the device as well as the server. It accepts only a shared-storage subdirectory, rejects protected top-level media/app directories, does not traverse destination symlinks, bounds manifest size and entry count, rejects duplicate or conflicting paths, and checks file lengths and hashes before touching the destination. The client checks the destination before placing staged files.

Push jobs require a registered GUID client advertising `push_job_id_v1`,
`push_resume_v1` and `push_manifest_v1` on PICO 4 Ultra Enterprise. There is one live job-based Push
execution path. Identity-less requests receive an explicit error; the old upload
endpoint returns HTTP 410. Historical durable execution records and receipts are
retained to prevent duplicate execution. Legacy serial-ID clients remain eligible
only for APK installation/update. The default 2 GiB limit applies to accepted file bytes.

Historical `DATA_DIR/bundles/` files are left untouched and are not referenced by
the job artifact store. After stopping the old server and checking that no old
client still needs a standalone download, back up this directory and remove it
manually if its contents are no longer needed. Do not apply this cleanup to
`push-artifacts/`, `push-work/`, or `push_jobs.sqlite3`.

Finish pending serial-ID Push/Sync jobs with the previous server before upgrading
to GUID identity. Old assignments are not migrated or resumed on serial clients;
queued assignments may remain pending. Retain those records and create a new job
for the registered GUID if delivery is still needed. A database reset is not
required, and an old pending record is not evidence of successful delivery.
Identity-less standalone Push messages do not settle old database-backed legacy
assignments. Startup adds no legacy-specific terminal cleanup. A retained assignment or
fence for the same device key can continue to block later work until the existing
reconciliation policy resolves it; records under a different serial key do not
block the registered GUID. Schema upgrades and their backups remain supported.

## State and revision

Each job has a monotonic 64-bit `revision`. Canonical mutations are committed and snapshotted in the same serialized SQLite operation. The current console receives:

- `PUSH_JOBS_SNAPSHOT` after connection,
- `PUSH_JOB_UPDATED` with a full job snapshot.

Creating later work or settling it before dispatch can change an older job's
Retry eligibility for the same device and destination. Those dependent revisions
commit with the source transition and enter the publication queue even if the
initiating request is cancelled. Artifact expiry likewise publishes changed Retry
controls. Unaffected historical jobs keep their revision and timestamp.

`PushJobManager.settle_result` reads the current assignment and fence, decides
normal/cancelled/late/opaque-fenced results, and commits outcome changes and
affected revisions in one transaction. A late result without cancellation clears
its exact fence while preserving the `unconfirmed` history; after cancellation,
the actual terminal success/failure is retained. Identical terminal replays do
not create revisions or publications. The returned `ResultSettlement` authorizes
transfer release, snapshot publication and ACK only after commit. A failed
transaction produces none of these effects; the client retains its result for
replay. Exact timeout recovery in `resume_interrupted` likewise returns every
snapshot affected by clearing its fence in the same transaction. No persisted-format
migration is required for these settlement changes.

The server coalesces pending publication by `job_id` and sends only the newest queued revision from a single best-effort publication worker. Admin WebSocket sends are concurrent across connections and individually bounded by `MDM_ADMIN_SEND_TIMEOUT`, so a stalled browser cannot hold a device owner lock or delay another browser. A failed or timed-out admin socket, including one whose initial canonical snapshot cannot be sent, is closed; the current console's existing reconnect loop opens a new socket after three seconds and restores state from a fresh full snapshot. The console treats `PUSH_JOBS_SNAPSHOT` as a full replacement, buffers updates that arrive before that initial snapshot, and ignores revisions that are not newer. Fence create/clear, including an opaque fence, revises every non-terminal job whose snapshot displays that device fence plus the terminal blocking job.

## Scheduling and connection ownership

The exact transfer waiter is registered before `waiting_transfer -> dispatching` commits and before the command is sent. Waiter cleanup is identity-checked, so a superseded dispatch task cannot cancel a replacement task's waiter. The durable `accept_deadline` is swept into short reconciliation only when no live dispatch task still owns the exact in-memory acceptance waiter. The local waiter owns the normal timeout; the durable sweep recovers process/background-task loss. Its transition compares the exact stored deadline in the same transaction, so a stale sweep cannot capture a later replay of the same attempt. After slot acquisition, the scheduler rechecks the live connection and capability. It then holds the same per-device owner lock used by REGISTER replacement and disconnect while performing the final session check and bounded `send_str`.

Job-v1 messages from a device are also checked and settled under that owner lock. Disconnect removes the old owner and commits its queue authority withdrawal and active reconciliation in one transaction before a replacement REGISTER may acquire ownership. A failed commit retains a per-device recovery task; registration flushes that pending event under the same owner lock before exposing the new session. Authoritative empty registration also repairs orphaned dispatched phases. It does not release an active Push transfer slot because the Android HTTP worker outlives the WebSocket. An exact active `downloading` report preserves ownership of an in-process live HTTP lease and also satisfies a still-live acceptance waiter. After a server restart, no HTTP token or active stream is recovered; the old URL is rejected and the client must report interrupted work before manual Resume can issue a fresh token and slot. The server maps `server_lease_revoked` to the existing per-device `download_interrupted` Resume gate. Once a replacement REGISTER owns the device, the superseded socket cannot settle an ACK, phase, transfer completion, result, or reconciliation report. Committed admin snapshots are queued for publication and sent after this correctness path returns; browser backpressure is not part of device ownership.

The timeout watchdog must retain a recovery owner if its DB update fails: it first
stops the HTTP handler and releases the exact transfer, then delegates the durable
transition to dispatch recovery. Artifact GC has its own single background loop;
a slow physical removal never holds up acceptance/reconciliation deadline processing.
Retry supersession compares the existing per-device `enqueue_seq`, including when
job timestamps are equal or the clock moves backward. Initial snapshots batch that
lookup instead of repeating a cross-job query for every visible job, and retrieve
each job's fences in one query instead of one query per device.


A failed acceptance probe on the management WebSocket does not stop independent
HTTP progress. If disconnect or an exact late active report wins the acceptance
timeout race, the scheduler preserves only the same live transfer waiter and lease
in a compatible reconciliation/downloading state. Its HTTP no-progress watchdog
still bounds the transfer; cancellation, terminal states, manual waits, and
replacement ownership cannot inherit that continuation.
For resumed commands, the earlier `accepted_at` remains historical evidence;
the current dispatch state and exact `accept_deadline` govern the new acceptance wait.

If a replacement REGISTER arrives before the old socket's disconnect callback,
it applies the same offline queue settlement under the device owner lock before
adopting the new report. Pending Resume authorization is withdrawn in either
order, while an accepted worker's healthy HTTP transfer retains its lease.

Artifact URLs in device commands are absolute HTTP(S) URLs derived from the accepted device connection's server authority and include a per-assignment `lease` query token. The canonical snapshot retains the relative `/artifacts/{artifact_id}` route for console/API use; it is not a downloadable job-v1 URL without an active lease. The server redacts the `lease` value from the HTTP access log, and it serves an artifact only when the stored file still has its recorded byte size (otherwise `404`).

## Restart and reconciliation

On server restart:

- `uploading` and legacy `packaging` jobs become `interrupted` and their owned work trees are cleaned;
- expired `created` jobs become `interrupted`;
- `waiting_transfer` returns to `queued`;
- dispatched phases become `reconciling`;
- active download URLs are not recovered after process restart; the old URL is rejected and the device must report `server_lease_revoked` before manual Resume can issue a new lease. The server maps this reason to the existing `download_interrupted` gate;
- dispatch is paused and no command is automatically resent;
- the operator re-enables an existing job through **Resume** in Needs attention, which sends `PUSH_FILES` for the selected target devices; this also covers an uploaded `ready` job whose original dispatch send was lost;
- scheduler wake-up immediately follows the durable re-enable and does not wait for its direct admin acknowledgement.

A missing DB-referenced immutable artifact is never substituted. Startup fails the work that still needs that artifact. Startup removes unowned UUID-named artifact directories, ZIPs and pending publications. Unknown names remain for the general stale-file policy.
Artifact reads reject symbolic links. When an orphan or expired artifact is itself a
link directly under the artifact root, cleanup unlinks only that entry, even if the target
is missing or outside the root.

A client process restart retains an Issue #94 job-v1 active record as
`interrupted` without starting work. It advertises the durable identity and
local offset, and waits for an exact server authorization before resuming.
Pre-Issue-94 job-v1 records without an immutable dispatch revision, and legacy
commands, keep the earlier `client_restarted` terminal/outbox cleanup behavior
because they cannot prove safe resume identity. Reconciliation accepts only
exact identity evidence:

- a matching active report restores the reported phase;
- an explicit pre-accept `absent` report requeues the same attempt at most once, and
  only while the device stayed connected after the command; after a disconnect it
  becomes `interrupted` instead of starting on reconnect;
- restart-origin `absent` becomes `interrupted` and is never automatically requeued;
- an elapsed accept deadline enters the short exact reconciliation probe even if its in-memory waiter was lost;
- an elapsed reconciliation deadline becomes `unconfirmed` only if the callback's stored deadline still matches and no live HTTP lease exists. A live lease defers reconciliation expiry. Its watchdog enforces the preparation and data deadlines and refreshes the reconciliation deadline before revoking the lease.
- a matching late result or exact `absent` clears its fence without rewriting the
  old terminal job, except that an exact result for an assignment with pending
  cancellation records its actual success or failure (an explicit cancellation
  receipt records `cancelled`);
- exact late interrupted evidence can recover the timeout-only case below; other
  rejected interrupted ownership is kept fenced until the client confirms cleanup;
- a different recorded job-v1 process UUID proves process replacement; a new job-v1 process that explicitly reports no active execution also safely replaces a legacy or offline-timeout fence that had no process UUID.

A late `interrupted` report, from REGISTER or `PUSH_RECONCILE_REPORT`, may reopen
only a device marked `unconfirmed` by `reconciliation_timeout` while its job is
`running`, `reconciling`, or `completed_with_errors`. It must match the exact
job/device, integer attempt 1, artifact, immutable integer dispatch revision, and
integer offset within the artifact size (booleans are not integers here). The
exact job-v1 fence must still belong to this assignment, with no other active
owner, pending cancellation, Retry for this device, or later pending/dispatched
work for the same device at an overlapping destination (equal, ancestor, or
descendant). The artifact must be retained and its
canonical physical file must have the recorded size; a GC tombstone rejects
recovery even when unlink has not finished.

All checks and changes share one serialized transaction. Recovery keeps the job,
attempt, enqueue order, artifact, and dispatch revision, records the validated
offset, clears timeout/terminal metadata and the exact fence, and rederives the
aggregate. Every fence-visible affected job receives a new revision. The target
returns to a manual Resume wait, even if an old grant was stored. Duplicate reports
make no change, stale deadline callbacks cannot terminalize it again, and cleanup
only releases the previously captured transfer waiter, never a replacement for
the same attempt. Restart preserves the manual wait. Client interruption expiry
and server artifact retention still bound recovery; it is not indefinite.

An exact terminal result from the current owner settles any dispatched active phase even if an intermediate phase frame was lost during WebSocket replacement. Reconciliation can replay a matching completed receipt after its original result was already ACKed, allowing a server that missed that ACK boundary to converge without rerunning the worker.

## Configuration

| Environment variable | Default | Meaning |
|---|---:|---|
| `MDM_PUSH_CREATE_TIMEOUT` | `600` | Seconds allowed before upload starts |
| `MDM_PUSH_MANIFEST_MAX_BYTES` | `2147483648` | Maximum declared and uploaded content bytes per job |
| `MDM_PUSH_MANIFEST_MAX_ENTRIES` | `5000` | Maximum declared and uploaded file count per job, up to 100,000 |
| `MDM_PUSH_COMMAND_SEND_TIMEOUT` | `5` | Bounded WebSocket send time |
| `MDM_PUSH_COMMAND_ACCEPT_TIMEOUT` | `15` | Wait for accept/reject before probing |
| `MDM_PUSH_ACCEPT_RECONCILIATION_TIMEOUT` | `60` | Pre-accept reconciliation window |
| `MDM_PUSH_RECONCILIATION_TIMEOUT` | `1800` | Seconds for manifest preparation after acceptance or the first GET and for accepted-work reconciliation without a live lease |
| `MDM_PUSH_ARTIFACT_RETRY_WINDOW` | `604800` | Seconds terminal artifact bytes remain available for recoverable retry |
| `MDM_PUSH_ARTIFACT_GC_INTERVAL` | `60` | Seconds between lease-aware artifact GC scans |
| `MDM_PUSH_RECENT_JOB_LIMIT` | `100` | Recent terminal snapshots returned |
| `MDM_PUSH_RECENT_JOB_DAYS` | `30` | Recent terminal metadata window |
| `MDM_ADMIN_SEND_TIMEOUT` | `5` | Per-browser WebSocket send timeout in seconds |

`MDM_MAX_CONCURRENT_TRANSFERS` controls the shared network resource. `MDM_TRANSFER_TIMEOUT` (default 600 seconds) remains the timeout for APK installation. Push holds a slot during manifest preparation, unless the device stays disconnected for 60 seconds. After preparation, 60 seconds without a successful data write triggers URL revocation and handler shutdown before the slot is released. Healthy transfers can run beyond 600 seconds.

## Deliberate file-layout differences from the proposal

The protocol and behavior follow the Issue #91 design. Three implementation-layout choices differ intentionally:

1. `PushJobManager` is in `push_job_manager.py` rather than `push_jobs.py`. `push_jobs.py` stays a dependency-free domain module used by `push_job_store.py`; importing the SQLite store back into it would create a circular dependency. The manager remains the sole policy layer above the serialized store.
2. `push_runtime.py` is the HTTP/WebSocket compatibility adapter rather than placing all Issue #91 routing into the already-large `server.py`. It installs explicit routes and consumes only job-v1 messages while leaving unrelated and old-client commands on the established server path.
3. The console bridge is `static/push-jobs-v1.js`. The file panels call its explicit submission API, while rendering and operator actions use canonical full snapshots. The existing picker, target selection, and unrelated operation controls remain in `index.html`.

On POSIX, both the published file and artifact directory rename are fsynced. Python has no portable directory-fsync handle on Windows, so Windows fsyncs the file and uses atomic `os.replace` but skips only the directory-handle fsync. This platform limitation is explicit rather than allowing artifact publication to fail on every Windows server.

## Message flow

```mermaid
sequenceDiagram
    participant B as Browser
    participant S as Server
    participant DB as SQLite
    participant D as Device

    B->>S: POST /api/push-jobs
    S->>DB: create job + assignments
    S-->>B: job_id, upload_url
    B->>S: POST /api/push-jobs/{job_id}/upload
    S->>DB: uploading -> ready once manifest and data are published
    B->>S: WS PUSH_FILES {job_id}
    S->>DB: dispatch_enabled=1
    S->>DB: queued -> waiting_transfer
    S->>S: acquire shared transfer slot; register exact waiter
    S->>DB: waiting_transfer -> dispatching
    S->>D: EXECUTE_PUSH_FILES(job_id, attempt, artifact_url + lease token)
    D->>D: persist active command
    D-->>S: PUSH_JOB_ACCEPTED
    S->>DB: downloading
    opt Manifest delivery
        D->>D: Recover local staging and recheck its identity
        D->>S: GET manifest with assignment lease
        D->>D: verify manifest SHA-256
    end
    alt Retained ZIP already verified locally
        D->>D: reuse local partial; skip HTTP
        Note over S,D: Exact Resume authorization and dispatch slot still required
    else Manifest placement already started, or no data left to receive
        D->>D: skip the data GET
        Note over D: Placement Resume rehashes staged and placed files while validating
    else Network transfer required
        D->>S: HTTP Range + If-Match + identity encoding + lease token
        opt No successful HTTP writes for 60 seconds
            S->>S: revoke token; abort and await exact handler; release exact slot
            D->>S: retry old URL + revoked token
            S-->>D: HTTP 409 X-Push-Lease-Status: revoked
            Note over S,D: Keep partial; manual Resume issues a new URL and lease
        end
        opt Server restarts while the device keeps downloading
            S->>S: discard in-memory lease; do not reissue the old URL
            D->>S: retry old URL + revoked token
            S-->>D: HTTP 409 X-Push-Lease-Status: revoked
            D-->>S: PUSH_RECONCILE_REPORT interrupted + server_lease_revoked + offset
            S->>DB: map to existing per-device manual Resume gate
            Note over S,D: Retain partial; Resume creates a new lease and reserves a slot
        end
        opt No artifact bytes received for 60 seconds
            D->>D: persist interruption reason; retain partial and original expiry
            D-->>S: PUSH_RECONCILE_REPORT interrupted + exact identity + offset
            S->>DB: requeue only this device with manual Resume required
            S-->>B: snapshot: download_interrupted
            Note over S,D: Repeated waiting reports retain work and replacement slots
            Note over S,D: Other devices continue; reconnect alone cannot resume this one
            opt Reconciliation deadline already expired
                S->>DB: verify timeout, exact fence, retained bytes, no supersession
                S->>DB: reopen manual wait + clear exact fence + revise affected jobs
            end
            B->>S: PUSH_FILES(job_id, target_devices, request_id)
            S-->>B: PUSH_FILES_SENT(request_id, requested targets, accepted_devices)
            S->>D: EXECUTE_PUSH_FILES with same assignment revision
            D->>S: HTTP Range + If-Match + identity encoding
        end
    end
    D-->>S: PUSH_PHASE validating (data received)
    S->>DB: validating; release exact transfer slot
    D->>D: confirm content verified
    D-->>S: PUSH_TRANSFER_COMPLETE
    D-->>S: DOWNLOAD_COMPLETE
    D-->>S: PUSH_PHASE applying
    S->>DB: applying
    D->>D: Check type and size, recheck hashes on Resume, then place files and prune Sync extras
    D->>D: atomically clear state.active and persist terminal outbox
    D-->>S: PUSH_FILES_RESULT
    S->>DB: one transaction: current assignment/fence + result + affected revisions
    DB-->>S: committed ResultSettlement
    S->>S: release authorized transfer; publish changed snapshots
    S-->>D: PUSH_RESULT_ACK accepted or permanent/retryable rejection
    D->>D: remove accepted/permanently rejected result; retain retryable result
    opt Operator cancels interrupted or unresolved offline work
        B->>S: CANCEL_PUSH_JOB(job_id, target_devices, request_id)
        S->>DB: persist eligible cancel requests; retain ownership until confirmed
        S-->>B: correlated accepted/partial result, or ERROR if all rejected
        S->>D: PUSH_RESUME_REJECTED(exact identity), on reconnect if offline
        D->>D: clear interrupted ownership; retain receipt; queue partial cleanup
        D-->>S: PUSH_RECONCILE_REPORT(absent)
        S->>DB: settle cancelled; allow next job
    end
    opt Device execution needs reconciliation
        S->>D: PUSH_RECONCILE_REQUEST(exact identity)
        loop Unresolved after 1, 2, 4, 8 seconds
            S->>D: PUSH_RECONCILE_REQUEST(exact identity, same connection)
        end
        Note over S,D: Stop on resolution/disconnect; final response window is 8 seconds
        S-->>B: PUSH_RECONCILIATION_STATE(checking or unavailable)
        Note over S,DB: Probe exhaustion never clears fences or grants Resume
    end
    opt Operator retries failed targets
        B->>S: RETRY_PUSH_DEVICES(job_id, target_devices, client_request_id)
        S->>DB: new job + unsuccessful online targets + shared artifact lease
        Note over S,D: Successful/cancelled/offline targets excluded; fences remain
    end
```

Activity log retains internal job history. Needs attention offers Resume / Retry /
Cancel for explicitly selected devices and individual rows.
