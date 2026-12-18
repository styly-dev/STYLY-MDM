# Developer Guide

Developer-oriented documentation for STYLY-MDM: build instructions, project layout, and protocol references.

For end-user setup and usage, see the [README](../README.md).

## Architecture

![Architecture](architecture.drawio.svg)

| Component | Location | Technology |
|---|---|---|
| Control Server | `mdm-server/styly_mdm/` | Python 3.10+, aiohttp |
| MDM Client | `mdm-client/` | Kotlin, OkHttp, PICO Business SDK |
| Web Console | `mdm-server/styly_mdm/static/` | Vanilla HTML / CSS / JS |

## Message Flow

![Message Flow](message-flow.drawio.svg)

### Durable Push / Sync jobs

See also [headset browser controls](#headset-browser-controls) for URL navigation
over the existing command connection.

**Push Files** and **Sync Folder** use server-owned UUID jobs, a SQLite-backed
lifecycle, immutable artifacts, and an Application-scoped client coordinator.
Venue maps use the Push/Sync HTTP sender and resumable Android downloader.
The configuration controller owns the map assignment and PICO import. APK
installation shares the server-wide download budget with both transfer types.
See [resumable artifact transfer](PUSH_JOBS.md#resumable-artifact-transfer).

`PushJobStore` serializes SQLite access; `PushJobManager` owns lifecycle decisions
and commits related state, fences, and revisions together. `push_runtime.py`
adapts HTTP/WebSocket messages and queues committed snapshots for admin publication.
`PushScheduler` owns dispatch tasks and exact transfer waiters. Artifact GC runs
separately from deadline maintenance. Normal and late command rejections share
the Manager's settlement rule: temporary state-storage failure preserves the
assignment in an existing manual Resume wait; transfer release follows commit.
Exact late interruption can reopen only a still-fenced reconciliation timeout,
with retained physical artifact bytes and no cancellation, Retry, newer work, or
other owner. Recovery and every fence-visible revision commit together and require
a fresh Resume. Both interruption and timeout cleanup preserve replacement waiters.
Retry and late recovery protect newer work at equal, parent, and child destinations;
SQL decisions and batched snapshots share the canonical directory-overlap predicate.
Overlap comparison uses conservative Unicode canonical caseless matching without
changing stored paths, transmitted paths, or fingerprints.

The Needs attention console offers Resume / Retry / Cancel per device and for
explicitly selected devices, without job cards. Rows reuse the Devices tab's
abbreviated, copyable Device ID. Retry creates an internal job for
only the selected eligible online targets; Cancel can withdraw a failed candidate
without rewriting its result. See [PUSH_JOBS.md](PUSH_JOBS.md#operator-controls).

`PushScheduler` owns bounded, connection/execution-specific reconciliation probes;
the Manager shares target selection for initial and exact-execution checks.
Resolution, disconnect, unavailable Push state, shutdown, or exhaustion stop
probes without changing durable safety gates. The existing publication worker
coalesces independently revisioned `PUSH_RECONCILIATION_STATE` updates; the optional
initial snapshot field `reconciliation` restores them after browser reconnect.
These admin-only additions require no APK or DB migration. Timing, cancellation,
transfer stalls, and reconnect behavior are specified in
[PUSH_JOBS.md](PUSH_JOBS.md#operator-controls).

On Android, `PushJobCoordinator` serializes events through its actor and uses
durable `state.active` as the execution owner. `PushFilesWorker` downloads and
validates the artifact, then waits for a durable applying checkpoint before
changing destination files. Registration, saved interruptions, and storage recovery
share one replay path for current interrupted ownership and pending results.
Download failure policy explicitly chooses bounded retry, operator Resume, or
terminal failure, independently of partial retention and reported reason.
Download cleanup preserves both body and persistence failures. A persistence failure
prevents automatic network retry; integrity failures retain terminal priority.

The console's `push-jobs-v1.js` keeps revisioned canonical snapshots and exposes an
asynchronous submission API to the existing file panels. Submission request IDs
survive retries; pending operator actions survive redraws. Resume/Cancel replies
and errors echo request IDs; Resume clears selection only from acknowledged
accepted-device IDs, independently of snapshot order. Retry uses its client request
ID and source job.
Simultaneous actions never settle by target-count guesses. Cancel reports accepted and rejected devices and
never acknowledges all-rejected requests as success. Unexpected server failures
also echo request correlation without claiming whether changes committed. Push state is rendered
separately from the latest Install/Verify result. Diagnostic logs omit command
payloads and parser exception details that could contain artifact lease tokens.

[`PUSH_JOBS.md`](PUSH_JOBS.md) is the canonical specification for protocol fields,
state transitions, Resume/Cancel/Retry eligibility, retention, recovery, deployment
compatibility, and message sequences.

### Headset browser controls

Select headsets or a group and use **Open URL** with a complete HTTP(S) address.
The address opens in each eligible headset and may interrupt its current experience.
Each selected headset reports its own result; offline, unsupported, busy, and failed
devices do not block dispatch to the others. LAN addresses are supported;
`localhost` refers to each headset. A result confirms
a browser launch request, not successful page loading or a first-run browser prompt.

Update the server and client APK together. This uses the existing WebSocket
connection, with no ADB, separate helper, or new permission. Only ready canonical
clients advertising `open_url_v1` are eligible; live device lists expose
`open_url_supported`. Older clients, legacy identities, and provisional connections
are ineligible. Capabilities refresh on same-socket registration and are never
inferred from version numbers.

| Direction | Message | Fields / behavior |
|---|---|---|
| Admin → Server | `OPEN_URL` | UUID `request_id`, nonempty explicit `target_devices` list, `url`; duplicate IDs are dispatched once |
| Server → Client | `EXECUTE_OPEN_URL` | Same request ID and original URL |
| Server → Admin | `OPEN_URL_SENT` | Request ID and device ID for each dispatched headset; dispatch only |
| Client → Server | `OPEN_URL_RESULT` | Request ID and fixed result `code` |
| Server → Requesting admin | `OPEN_URL_RESULT` | Request ID, authoritative device ID, `status=requested/fail`, fixed code/message |

`BrowserControl` validates before dispatch, fans out concurrently, permits one
in-flight request per headset, and accepts each result only from that headset's
original, current registered socket. Single-target requests retain the same wire
format. Wildcards and an empty target list are rejected. An invalid URL or target
list fails the request without dispatch; eligibility and transport failures are
reported per device. Server validation also applies the client parser's rules: it
rejects `" < > ^ { | }` and backticks, brackets outside an IPv6 host, and `#`
inside the fragment, so no headset receives an address it would refuse. A stalled
socket send is bounded to five seconds independently
of peers. Pending slots are reserved synchronously; owned background send tasks keep
the admin connection responsive to subsequent commands and are cancelled on shutdown.
Unconfirmed requests expire after 18 seconds and are never retried automatically.
A launch still waiting on a replaced socket cannot be confirmed. The next request
for the reconnected headset releases it and reports it as unconfirmed. A running
Close All Tabs keeps its slot, because its ADB operation continues after a reconnect.
Only static result messages reach the console; URLs and exception details are not
logged, persisted, or included in results. URL transport uses the existing trusted
LAN connection, which is not encrypted by default.

The console snapshots selected device IDs and labels for each request, including
offline and unsupported peers so their outcomes are visible. At least one capable
online device is required to submit. Selection/group changes during execution do
not alter pending targets. Results are matched by request ID and device ID; duplicate,
late, and unrelated replies cannot settle other rows. The panel shows aggregate
completion and per-headset messages. Timeout or connection loss fails only unfinished
rows and retains already completed results. A retry requires a new explicit action.

Android validates again. `BrowserLaunchRequests` creates a random one-shot token
and calls PICO `pbsStartActivity` to open `BrowserLaunchActivity`. Only the token is
passed in vendor extras; the URL and original connection remain in private memory
with a 12-second expiry. The exported activity rejects unsolicited, expired, and
consumed tokens. An expired token consumed by a late resume reports `timeout`.
Process loss, service destruction, and socket replacement invalidate pending
navigation, and a request left by a replaced socket does not block the next one.
Delayed timeout callbacks cannot clear newer work.

The activity waits for `onResume` before opening the browser, avoiding Android's
background activity restrictions on direct service launches. It resolves
`ACTION_MAIN` / `CATEGORY_APP_BROWSER` without a URL, then launches `ACTION_VIEW` /
`CATEGORY_BROWSABLE` restricted to that package. This preserves the PICO fix from
[IMMENSIVA-MDM PR #2](https://github.com/krispatl/IMMENSIVA-MDM/pull/2): a browser's
launcher and URL entry point need not be the same activity. Only the URI scheme is
lowercased for Android matching; path, query, and fragment are preserved. Missing
browsers, chooser resolution, vendor failures, and missing callbacks report
explicit failures. The handoff activity closes after dispatch.

Host tests cover URL validation, single- and multi-device WebSocket dispatch/results,
capability refresh, mixed eligibility/transport failures, duplicate IDs, stale sockets,
timeout, busy requests, one-shot token expiry, and out-of-order console feedback.
Physical PICO testing remains necessary for vendor activity
launch from background, browser chooser/first-run prompts, and actual page loading.

References: [PICO Enterprise API](https://business.picoxr.com/us/doc/EnterpriseAPI-Intro),
[Android web intents](https://developer.android.com/guide/components/intents-common#Browser),
[Android background activity restrictions](https://developer.android.com/guide/components/activities/background-starts).

### Close all browser tabs

The Browser panel also offers **Close All Tabs on Selected**, independently of the
URL field. It follows [IMMENSIVA-MDM PR #4](https://github.com/krispatl/IMMENSIVA-MDM/pull/4).
Each selected canonical, online HMD runs independently. The operation shares the
same per-headset busy slot as Open URL, including across admin connections.
Offline, unsupported, or failed peers do not prevent other headsets from finishing.

This operation uses **authorized host ADB**, because [Chromium restricts Android
DevTools socket access](https://chromium.googlesource.com/chromium/src/+/main/content/browser/android/devtools_auth.cc)
to shell/root or the browser's own UID. Install Android
platform-tools on the server and expose `adb` on its `PATH`, or set `STYLY_MDM_ADB`
to its executable path before starting the server. This supports macOS, Windows,
and Linux. Enable network debugging on each HMD at port 5555 and authorize the
server beforehand; the server does not grant debugging permissions automatically.
Without ADB, Close All Tabs is disabled. No additional client APK update is needed
for this operation on an existing canonical-ID client; Open URL retains its client
capability requirement. A discovered ADB executable is a prerequisite, not proof
of network authorization or browser support.

`BrowserTabs` validates the registered IP address, connects to ADB, then reads the
published Device-ID-Provider MediaStore namespace (`Pictures/Device-ID-Provider/`,
including subdirectories, excluding pending images). It requires exactly one valid
lowercase `GUID.png` entry matching the selected canonical ID. Missing, ambiguous,
inaccessible, or mismatched identities fail before touching the browser. Hardware
serials are never substituted for GUIDs. Multiple valid Provider images are rejected
conservatively, even if the Provider itself would choose the oldest; the images
are never changed or deleted by this feature.

After identity verification, the server resolves MAIN/APP_BROWSER without a URL
and selects only `weblayer_devtools_remote_<pid>` belonging to that browser's main
process. If necessary it opens the browser to restore saved tabs; a blocked launch
or missing socket produces an explicit failure. It creates one temporary loopback
ADB forward, snapshots `/json/list`, and sends one `/json/close/<id>` request per
original page target. Workers and newly opened tabs are not targeted. A lost close
response is verified by listing tabs again, never by retrying the close.

The result is `confirmed` if no tabs remain, or only one newly created empty tab
remains; otherwise it is `partial` with closed/remaining counts. This can interrupt
an experience and discard unsaved page state, but does not clear cookies, login
sessions, bookmarks, history, downloads, or other browser storage. No `pm clear`
or force-stop fallback is used. HTTP redirects are rejected, responses are capped
at 1 MiB, and page titles/URLs are never returned, logged, or persisted. Each request
removes only its own temporary forward, including on failure/cancellation and when
ADB adds warning lines to the allocation reply. Removal is best effort: a failed
removal does not replace the tab result or the cancellation.

| Direction | Message | Fields / behavior |
|---|---|---|
| Admin → Server | `CLOSE_BROWSER_TABS` | UUID `request_id`, explicit nonempty `target_devices`; duplicates dispatch once; no URL required |
| Server → Requesting admin | `CLOSE_BROWSER_TABS_SENT` | Request ID and device ID; operation started, not confirmation |
| Server → Requesting admin | `CLOSE_BROWSER_TABS_RESULT` | Request ID, device ID, `status=confirmed/partial/fail`, code/message; successful verification includes `closed_tabs` and `remaining_tabs` |
| Server → Admin | `DEVICE_LIST` | `close_browser_tabs_supported` reflects server ADB availability and canonical online readiness, independently of `open_url_supported` |

The server bounds close operations to 90 seconds; the console waits 95 seconds.
Cleanup can extend cancellation briefly. Per-device results retain the original
selection snapshot, and failure/timeout never causes automatic retries. A timeout
does not imply that no tabs closed; check the HMD before explicitly trying again.
Host tests cover transport, identity checks, tab snapshots and verification, cleanup,
multi-device dispatch, and console results. Physical PICO socket availability,
authorization, browser lifecycle, and retained browser data still require HMD testing.

### Configuration packages

The client advertises configuration package support when the app process sees
`Build.MANUFACTURER` equal to `Pico` (case-insensitive) and `Build.PRODUCT`
equal to `PICO 4 Ultra Enterprise`. On DEV-005, the ADB shell reports
`ro.product.name` as `sparrow`, while the app reports the enterprise product name.
Operator-facing Wi-Fi behavior is in [Wi-Fi settings](WIFI_SETTINGS.md).
Device cards in Group Settings start collapsed. Opening a card shows each
setting's reported result for the current deployment.

#### Groups and deployment

A device belongs to at most one group. A group holds its members and an
optional package reference, and several groups can share a package. A package
stores the editor's saved settings, including Wi-Fi passwords and unchecked
values, with its published revision and deployment time. The server derives
the managed settings sent to devices from the saved values.

- **Duplicate package** copies the saved settings, including unchecked values,
  Wi-Fi network order and passwords, into a new unpublished package. The editor
  opens the copy under its own name and edit revision. Follow the usual
  **Save & deploy** and group assignment steps to deploy it.
- **Save name** appears when only the package name has changed. It updates the
  name in open consoles. Assigned groups keep their current policies and deployment
  times, and unpublished packages stay unpublished.
- **Save & deploy** in the editor saves the settings and publishes a new revision
  for every group using the package, in one commit. Choose **Deploy** on an
  unchanged published package to send a fresh revision. If another console edits
  the package, use **Reload package** to review the latest saved version.
  Redeploying the saved package from a group leaves the editor available.
  Reload keeps edits to other settings. When both consoles changed the same
  setting to different values, it uses the server value and names that setting
  for review.
- **Deploy** in group **Settings** assigns a published package to the group with
  a new group deployment revision and assignment time. A new package must be deployed once from the
  editor first. Deploying the package already selected for the group publishes
  a new shared revision.
- **No managed settings** releases every managed setting for the group and leaves device
  values in place when each device receives the release. A device still reporting
  an earlier deployment shows **Release pending**. Offline devices receive the release
  when they reconnect. For a Wi-Fi package, the confirmation notes that auto-connect
  flags stay on the headset.
- Turning off **Manage** for Wi-Fi keeps the saved network values and credentials.
  Incomplete unsaved rows do not block deployment of the other settings.
- The confirmation counts every affected group and member, including offline
  devices. The server rejects the deployment if the revision or targets changed
  since the preview.
- **Device status** counts members that reported success for the current
  revision, out of all members. It follows the name sort of the Devices tab in
  Manage Groups. Unlabeled devices appear first in Device ID order, and members
  missing from the device list appear last.
- A setting missing from the published snapshot is released on the device.
  Deleting a group releases its members. A referenced package cannot be deleted.
- The group Devices editor sends only staged changes with the expected group of
  each device. The server rejects the whole edit if an owner changed or an
  added device has no registry record. Save previews the package or release for affected
  devices and checks the effective deployment revisions of the edited groups.
  Delete checks the group list version captured when the operator confirms.
  Existing members without a record can still be removed. Callers that omit
  these concurrency checks retain their previous behavior.
- Unsaved membership edits are kept per device and overlaid on the latest group
  list until the list matches them. The Settings tab and device commands use
  committed membership. Renaming or reselecting the open group keeps the draft,
  and other consoles warn if a group with unsaved edits disappears.

Expanded group rows use ascending device-name order. Both those rows and
**Group Settings → Device status** show the online headset’s current SSID when
available. Hover over the SSID for the access point’s BSSID when reported.
The SSID is hidden when Android withholds it, including when location access or
the device’s Location switch is off.

#### Server registry and delivery

Groups, package references, and the package catalog form one registry snapshot.
A mutation saves the new snapshot before readers or devices see it. Forgetting
a device removes its record and membership in the same save. After creating,
renaming, or deleting a group, the requesting console receives the
acknowledgment before the group list. After a membership edit, it receives the
updated group list followed by the acknowledgment on its own connection.

Group snapshots carry a `revision` that advances with committed group or
package changes. The console orders HTTP and WebSocket snapshots by this
revision within one `server_instance_id`. The counter starts at zero when the
server loads the registry. A group deployment returns the
snapshot captured at commit, so the console can display the new deployment
immediately. The current WebSocket can establish a new server instance after
a restart. HTTP responses from the previous instance are ignored.
Package availability comes from the group snapshot. Reloading an unavailable
catalog requests that snapshot and waits for the WebSocket to reconnect if needed.

The server sends the effective snapshot on registration, publication,
assignment changes, group renames and deletions, and membership changes.
The server queues headset delivery before notifying admins, so a slow console
cannot hold back device policy. Each connected device has at most
one coalescing delivery task. Its serialized WebSocket write waits until the
current policy can be sent, and lifecycle cleanup cancels it on disconnect,
replacement, or server shutdown. HTTP Retry requests have a bounded send time.
There is no persisted device delivery queue: offline devices receive the latest
snapshot when they register again.

Retry sends one token for the device's current package and revision. The server
validates it after taking the device's WebSocket send lock and returns a
conflict if the assignment changed. Retry is not queued for offline devices.

Telemetry registry saves (`BATTERY_UPDATE`, `WIFI_STATE`, `CONFIGURATION_STATE`),
ordinary re-registrations, and disconnect timestamps are coalesced to one per
second and flushed on shutdown. New devices, identity-kind changes, re-adoption
after retirement, and admin and package changes are saved immediately. Admin
`DEVICE_LIST` broadcasts are coalesced, and each console send has a five-second
timeout. The client sends `WIFI_STATE` only when its public state changes.

#### Client application

The client waits for TobService, then durably claims each attempt before
writing. It reads back every setting it writes and records the results.
Failed or interrupted attempts wait for Retry when the same active deployment
is delivered again in the same OS boot. An explicit Retry token is used once and survives a socket
replacement for the same assignment.

If the SDK connection dies during scalar settings, the client records completed
results and waits for TobService to reconnect. It resumes the current assignment
automatically, reads back writes that may have reached the headset, and retains
any accepted IPD result. IPD and the PICO home app (`startupApp`) have no
readback, so a call that had not reported a result before the connection died
is sent again.
A release or replacement cancels the pending work.
After a client process restart in the same boot, use Retry or **Reapply settings**
to resume an interrupted attempt.

- **New deployment:** the client reads every managed setting and records fresh
  results for the new revision. It writes and reads back settings that differ.
  Wi-Fi checks the saved profiles and auto-join flags on the headset. When
  those settings match and the saved evidence for the requested credentials
  matches the live Android network ID, it retains the existing connection.
  Without a matching network ID, it writes the credentials again. A changed
  assignment rechecks settings even when it returns to an earlier revision.
- **Redelivery in the same boot:** the current revision reuses its recorded
  attempt, including after an app restart. A new assignment after a release
  clears the old attempts in the same write that caches the assignment.
- On **OS boot**, the client reapplies every setting in the saved assignment, even
  without the server. A saved release disables offline reapplication and Wi-Fi
  management. **Reapply settings** on the headset applies the saved assignment
  again. A headset must receive a package once before it can reapply offline.
- The client writes the current assignment or release and the
  attempt journal in one atomic private file, `configuration-packages.json`.
  Active assignments include Wi-Fi credentials. On a first install or upgrade
  from a client without packages, the headset receives its assignment from the
  server.
  The attempt journal records per-setting results and used Retry tokens.
  Scalar results are saved before Wi-Fi starts. A recoverable exception or a
  process stop before results are saved leaves an interrupted attempt that
  Retry or **Reapply settings** can resume. Storage errors block application
  until the next delivery, Retry, or headset reapply succeeds; a malformed
  record or journal is replaced by the next authoritative assignment or release.
  A release that cannot be saved stops the current Wi-Fi work, and the next
  delivery retries the save.
- **Notice:** after saving a fully applied result, the client shows the PICO
  notice `STYLY-MDM Package Applied!` once. After a boot reapply it first waits
  up to 30 seconds for XR Shell readiness. A reused result shows no notice.

Most scalar settings use the pinned PICO Enterprise SDK and read back the saved
value. The screen-off delay never exceeds the sleep delay. Scheduled shutdown
uses local device time and a weekday mask, and an enabled schedule blocks the
self-update power-cycle fallback. See the
[PICO Enterprise SDK reference](https://business.picoxr.com/us/doc/EnterpriseAPI-Intro).

**PICO home app** under **Basic settings** configures the app opened at boot
and by the Home button. Enter its Android package name (for example,
`com.example.viewer`). When the target app is missing, the client requests the
PICO default through `setLauncher(null)` before reporting
**Waiting · App not found on the headset** with the package name. If the request
fails, the console reports a failure and offers Retry. The client checks the
active assignment on package removal, installation, package enablement changes, and cached startup,
including offline startup. In-place APK updates skip the removal path.
Headset Settings names the missing app and explains that installation resumes
application.
Completing the deferred application updates only the home app result in the
current deployment. Retry remains available for other failed settings.
An installed but disabled app appears as **App disabled on the headset** in
the console. Enable the app, then use **Retry**. Removing the disabled app
restores the PICO default and starts the same wait for installation.
A successful TobService `setLauncher(packageName)` result appears as
**Accepted**. Restart the headset and verify the Home action. Deploy a managed
empty package name to restore the PICO default with `setLauncher(null)`.
Clearing **Manage** releases management and preserves the current Home setting.
The per-device **Startup App** command can bring another app to the foreground
three seconds after the MDM service starts. Clear that per-device setting if the
PICO home app should stay in the foreground after boot. The Home button still
opens the configured PICO home app.

**Show PICO dock** under **Basic settings** controls PICO's navigation bar.
Select **Manage** and deploy **Off** to hide it or **On** to show it.
On PICO 4 Ultra Enterprise running PUI 5.15.7, the dock updates without a
headset restart. The client reports **Applied** when TobService reads back the
requested `SFS_NAVGATION_SWITCH` value. Older package-capable clients report
**Unsupported** for this setting. Clearing **Manage** preserves the current value.

**App updates** and **System OTA updates** under **USB & advanced** set PICO's
update permission switches `SFS_SYSTEM_UPDATE_APP` and `SFS_SYSTEM_UPDATE_OTA`.
On DEV-005 (PUI 5.15.7) they map to `persist.accept.systemupdates.app` and
`persist.accept.systemupdates.ota`. Whether turning a switch off blocks an
actual app or OTA update has not been verified. Each setting is optional and
reports the value read back from TobService.

**IPD** under **Basic settings** has a slider from 62 to 72 mm in 0.5 mm
increments on PICO 4 Ultra Enterprise. The server and client enforce these
limits. Managing IPD can move the headset's lenses. A successful `pbsSetIPD`
callback is reported as **Accepted** because TobService exposes no supported
physical position readback. The client reapplies
managed IPD on each OS boot and on headset **Reapply settings**. Within one boot,
ordinary delivery and console **Retry** reuse the accepted value only when the
immediately preceding active assignment requested that same IPD and its latest
attempt recorded acceptance. This also applies to a new revision or a different
package. A change of value, an intervening assignment with no accepted IPD, or a
release requires a new SDK request.

**LBE** groups the mode and venue map. With **Manage** enabled, choose **On**
or **Off**. **On** requires **Safety zone** set to **Manage / On** and a PICO
map ZIP. Upload one or choose a previously uploaded map. **Off** preserves the
package's map selection and any ZIP
already on the headset. PICO can open map setup when LBE is re-enabled
without importing a ZIP, even when an earlier ZIP remains on the headset. Deploy map changes
before a session and confirm that the headset can locate itself at the venue.
If the console shows that the selected ZIP is missing from the map library,
upload it again or select an available ZIP before deploying.

Packages saved before the Safety zone requirement can still be opened and
edited. Set **Safety zone** to **Manage / On** and deploy the package before
assigning it or moving headsets into a group that uses it. Clearing an
assignment leaves the headset's current settings in place. Update the client
on the target headsets before relying on this order in a single deployment.

The server accepts single-disk ZIP and Zip64 venue maps up to 512 MiB. Before
opening the ZIP it limits the central directory to 10,000 entries and 16 MiB.
It stores the original upload by SHA-256 under `lbe-maps/` in the MDM data directory. The server deduplicates matching
bytes. Re-uploading the original ZIP checks the stored bytes against their
SHA-256 and repairs a missing, truncated or corrupted archive when its
registered metadata is intact. On POSIX, the server restricts the library root to
owner-only access. Published map ZIPs have no aggregate quota or
console deletion action. Abandoned upload staging directories become eligible
for cleanup after 24 hours, including when the server restarted before then.

A package stores the map name, size and digest. The download credential is
valid for 24 hours while the device's deployment revision and map match.
It survives a WebSocket reconnect. A server restart invalidates outstanding
credentials and the device receives a fresh credential when it reconnects.
While the device stays connected, a battery update within ten minutes of expiry
triggers an ordinary delivery of the current policy with a renewed credential.
After an HTTP 401 or 403 the headset keeps the partial ZIP and waits for a
new download credential. A delivery with a renewed credential resumes from
the saved byte offset.
The map endpoint streams the original library ZIP through the Push Files artifact
sender. The server holds one slot from the shared transfer pool while writing the
response. If all slots remain busy, the map endpoint returns a queued response;
the client waits and retries while the assignment is still current. A fresh
request rechecks the token, deployment revision and map digest.

On the headset, the Push Files downloader requests the exact SHA-256 ETag,
resumes a partial file with an open-ended Range, retries network interruptions,
and verifies the completed bytes. Push job state, destination extraction and
sync deletion belong to Push Files. The map cache and import belong to LBE.
The 60-second no-progress timeout applies to the byte transfer, not to explicit
queue waits. A superseding assignment cancels the old map's HTTP request or
retry wait. The LBE map operation, including its Safety zone prerequisite,
precedes the remaining settings, so Wi-Fi can wait for a large map. If the SDK binding changes during
the transfer or import, the client resumes the current assignment when the SDK
is ready.

After verifying the downloaded ZIP, the client applies and reads back Safety
zone On before checking or importing the map. A matching Safety zone value
requires no write. The client imports through TobService from
`/sdcard/maps/styly-mdm/` and checks Safety zone again before ensuring LBE On.
It then compares the active map to
that exact local ZIP with `isMapInEffect` (0 for the active ZIP and 1 for
another map on PUI 5.15.7). When the boundary is unmanaged, a previously
applied map can be reused if the cached ZIP matches the active map. An
explicit Retry or headset Reapply imports it again.

MDM keeps the ZIP of the last map confirmed active by PICO while downloading
or importing its replacement. The active digest survives a client restart.
Once PICO confirms a different ZIP is active, MDM records its digest and
removes the old MDM-owned ZIP. Starting another download also removes abandoned
partials, staged ZIPs and superseded MDM downloads that PICO has not confirmed active.
MDM validates a download as `<sha256>.staged`, records ownership, and only then
renames it to `<sha256>.zip`. An interrupted install therefore never leaves an
MDM ZIP without an ownership record. The next acquisition of the same map
verifies the staged ZIP again and installs it without a download. Cleanup keeps
operator ZIPs, including one placed beside a staged ZIP, and ZIPs with only an
older, pre-validation ownership record.

When the package also manages the temporary play boundary, importing the
active map can reset that boundary. The client imports only when LBE is off
or PICO identifies a different map. It tries an unavailable SDK read up to
three times. If the read still fails or PICO returns an unrecognized code,
the map and boundary are left in place. To initialize a headset whose active
map cannot be identified, deploy the map with LBE On first, then add the boundary.

Both LBE results report `LBE_SAFETY_ZONE_REQUIRED` when the package lacks
managed Safety zone On or the client cannot verify it. Other settings in the
package continue to apply. Before applying Safety zone Off, the client must
confirm that LBE mode is Off on the headset. If the package also manages LBE
Off, the client applies it first. If LBE is unmanaged, the client only reads
its state. If LBE is On or cannot be confirmed Off, the Safety zone result
reports `LBE_MODE_OFF_REQUIRED` and the client leaves Safety zone unchanged.

An invalid map descriptor reports `INVALID_VALUE`. If the import succeeds but
the required LBE On step fails, the map reports `MAP_MODE_NOT_APPLIED` and the
mode result gives the SDK failure. A successful comparison reports
`MAP_ACTIVE_VERIFIED`. After import, a
different active map reports `MAP_ACTIVE_MISMATCH`; a failed, unsupported
or timed-out comparison reports `MAP_VERIFICATION_UNAVAILABLE`. The package
reports the LBE pair as incomplete even if the mode switch reads back On.
A timeout waiting for the **import** callback has a separate `CALLBACK_TIMEOUT`
result because PICO may still be importing.

**Power on when USB is connected** under **USB & advanced** manages the PICO
`SFS_USB_BOOT` switch. When enabled, connecting USB power starts a powered-off
headset. The client reads the switch back after applying it.

**Developer options menu** under **USB & advanced** sets the PUI Developer tab
visibility flag (0 or 1), which PUI reads when its Settings screen opens. It
needs `WRITE_SECURE_SETTINGS`, granted over ADB with
`pm grant --user 0 com.styly.mdmclient android.permission.WRITE_SECURE_SETTINGS`.
Without it the item reports `PERMISSION_DENIED`.

**Map retrieval confirmation** under **Safety & sensors** controls the PUI popup
shown after an LBE map is retrieved (`SFS_BOUNDARY_CONFIRMATION_SCREEN`).
The setting can be preset while LBE mode is off on PUI 5.15.7.

**Temporary play boundary** (`temporaryPlayBoundary`, PICO
`SFS_ALLOW_RESET_BOUNDARY`) requires managed LBE **On** and a selected map ZIP.
Changing the value automatically restarts the headset once on PICO 4 Ultra
Enterprise with PUI 5.15.7. Deploy changes between sessions. A matching value
requires no restart.

The client finishes the other settings, including Wi-Fi, and verifies that LBE
is active and the selected ZIP matches PICO's current map. An unavailable or
different map blocks the switch. Before a change, the client records the
deployment revision on the headset and reports **Waiting for restart**. After
boot, it checks the active map and reads the switch again. A matching readback
completes that deployment. If only the MDM process restarts, it checks the
saved write record before continuing to report a pending headset restart.
A previously handled change is verified without writing it again. If its
value still differs, deploy a new revision to authorize another change.

The client records a reservation before the restart checkpoint and records
setter intent before calling PICO. If the process dies with only the reservation
saved, **Retry** on that headset can make the first write for the same revision
after restart confirmation. The client checks LBE, the active map and the switch
again. A saved setter intent prevents a second write. Older ledger records that
cannot distinguish a reservation from an already-matching value remain read-only.

After a failed or interrupted attempt, the client can resume the map transfer
automatically. Its first boundary change still requires operator confirmation
through **Retry** or **Reapply settings**. A new deployment keeps its normal
first delivery, including when an offline headset reconnects. Earlier
package-capable clients that do not implement this setting report it as unsupported.

Unenroll headsets from PICO Business Device Manager before managing them with
MDM. In testing, BDM reapplied its sleep policy after Wi-Fi connected.

#### Wi-Fi implementation

A managed Wi-Fi value contains `networks`, `auto_return`, and optional
`prioritize_networks` (default `true`). Android selection uses
`prioritize_networks: false` and requires `auto_return: false`. Wi-Fi is
applied after the ordinary settings and before the temporary play boundary.

**Adapter.** MDM adds new profiles with `WifiManager` and records the MAC policy
it supplied. Managed Wi-Fi requires the ADB provisioning grant `DUMP`.
Without it, readiness and apply results report `DUMP_PERMISSION_MISSING`.
Before rewriting a saved network, the adapter reads its MAC randomization
setting from the configured networks in `dumpsys wifi`. It matches the saved
network ID and either the full SSID or the masked form observed on PUI 5.15.7.
An unrecognized or ambiguous dump yields `CONFIG_READ_FAILED` before that
profile is written. For profiles recorded at creation, the adapter first tries
`WifiManager.updateNetwork`. For other profiles, or if Android rejects the
update, it calls `pbsCommonMessageLocked("allow_wifi_auto_join", …)` with the
saved ID and a configuration whose SSID is null. This update-by-ID payload is
undocumented in the [PICO Enterprise API reference](https://business.picoxr.com/us/doc/EnterpriseAPI-Intro).
A missing or nonzero `key_result_code` yields `UPDATE_FAILED`.

The adapter can continue with other candidates after a profile update fails.
Once at least one candidate is saved and read back, the client sets auto-join
by saved ID with TobService `allowWifiAutoJoin(null, networkId, allowed)`.
It confirms the flags by reading `WifiConfiguration.allowAutojoin` through
reflection.

**Priority mode.** One scheduled worker owns policy operations, adapter writes,
scan requests and decisions. Application and ongoing
priority monitoring share one Wi-Fi network callback while observation is
needed. Callback delivery prompts the worker to read the current connection
snapshot. Android stamps observations on receipt so a synchronous adapter call
cannot make a timely observation look late. Scan broadcasts record
their receipt time before the worker reads and checks the scan results.
The scan session owns its receiver registration. A registration failure leaves
the session stopped so the next readiness or connectivity check can retry it.

- If the first listed network is connected and still usable after the save,
  the client keeps it. Otherwise it selects candidates in order. Each candidate
  gets up to 12 seconds including disconnect and IP acquisition, within the
  overall 60-second limit. The controller checks the latest snapshot again
  after a disconnect request. It bases timely IP acquisition on the observation
  timestamp and gates new adapter mutations by the current time. A fresh usable
  connection to the candidate can finish selection during disconnect once the
  earlier and unrelated associations have cleared.
- The package result is `SAVED` once profile and auto-join readback succeeds
  and the client durably stores the applied profile. Connection selection
  and fallback can continue after that result. Save and readback failures
  are reported even when a candidate connects.
- The client updates existing profiles by ID and retains them on update failure.
  Before changing a password, the client drops the saved network ID used to
  trust the previous key. Android can reuse authentication from earlier in
  the same boot, so an existing connection does not verify a changed password.
- After a disconnection with more than one candidate, or with a cached fallback
  profile, the client waits 8 seconds plus up to 3 seconds of jitter. It keeps a
  connection Android has restored, or selects candidates in order. Failed
  rounds double the wait up to about one minute. When Wi-Fi is off, the client
  waits for it to become available before selecting candidates.
- Automatic return requests its first scan within 30 seconds of starting to
  monitor a lower candidate. Five follow-up scans use one-minute intervals,
  then scans use five-minute intervals. Each interval adds up to 10% jitter.
  Failed scan requests end the one-minute checks for that session and retry
  after 10, 20, then 30 minutes. Any visible higher candidate triggers
  a switch. If it fails, the client reselects the previous candidate. Attempts
  wait five minutes, doubling up to 30 minutes after failures. Scans pause
  during that wait, which is kept in memory.

**Android selection** saves the profiles and flags, reports `SAVED`, and does
not select networks or monitor scans.

A release stops active selection and monitoring in the running process even
if `wifi-policy.json` cannot be read or written. If automatic return disconnected
the previous fallback and Android has no Wi-Fi association at release, the
client requests that saved fallback once. A selection already issued during
fallback recovery counts as that attempt. On restart, the client reads the
saved package release before starting Wi-Fi monitoring. If the package release
could not be saved, the headset can resume its previous assignment until it
receives the release again.
The release preserves saved networks and auto-join flags.

##### Saved-network update verification

The November 2026 tests used DEV-005, a PICO 4 Ultra Enterprise running
PUI 5.15.7, Android 14 and TobService 4.3.30 without a Device Owner.
A test harness ran the production adapter against two temporary profiles.
The MDM-created profile updated through `WifiManager` and the externally
created profile through TobService. We compared the saved IDs, MAC
randomization settings and DHCP settings before and after each update and
confirmed that the headset obtained IPv4 on the test access point.

In a separate Console deployment to an externally created WPA2 profile,
the supplicant reported `WRONG_KEY` for an incorrect password. After deploying
the correct password, the headset obtained IPv4 on the same saved network ID
with its original MAC policy.

#### Headset Settings screen

The **Permissions** section summarizes file access and Wi-Fi readiness.
**Permission details** lists each Wi-Fi grant and the
Location switch, and refreshes when the operator returns from Android settings.
When both location grants are present, the running service adds its `location`
foreground service type. **Device configuration** shows the assigned group and
the deployment time of its active group revision in local time.
Reconnecting from Settings keeps that screen open. An assigned Startup App
launches when the service starts for a boot or system reason.

#### Package API and device reports

Management HTTP routes, including package reads, and `/ws/admin` require an
allowed Host even when the client omits Origin. A supplied Origin must also
match the request. Browser connections to `/ws/device` receive both checks.
Native headset connections without Origin and device downloads can use the
headset's configured server name. See the [server configuration](../mdm-server/README.md#configuration)
for additional admin DNS names. A rejected Host returns 403 with
`Invalid request Host`, and the server logs one warning per host, up to 32
hosts per run. Browsers hide the WebSocket handshake status, so when
`/ws/admin` closes before opening, the console requests `/api/packages` and
shows a message naming `MDM_ADMIN_HOSTS` if that request is rejected for its Host.

| Surface | Contract |
|---|---|
| `GET /api/packages`, `POST /api/packages` | GET returns package names and edit/publication revisions, plus the setting definitions used by group results. POST creates a package by name. |
| `GET /api/lbe-maps/{sha256}/download` | The device supplies its deployment revision, device ID and map bearer credential. The response uses the Push Files transfer implementation with a SHA-256 ETag and byte ranges. A `503` with `X-MDM-Transfer-Status: queued` and `Retry-After` asks the device to wait for shared capacity. |
| `POST /api/packages/{id}/duplicate` | Accepts the new `name` and the source package’s `expected_revision`. Returns the new editor profile. A stale source revision returns 409. |
| `GET /api/packages/{id}` | Returns package identity and name, `edit_revision`, `published_revision`, the saved editor `settings`, including unchecked settings and Wi-Fi passwords, the editor `sections`, and `impact` with group and device counts and a token. |
| `PATCH /api/packages/{id}` | Accepts `name` and `expected_revision`. A rename updates `edit_revision`, returns the editor profile, and broadcasts the catalog to open consoles. Published and group deployment revisions and times stay the same. A stale edit revision returns 409. |
| `POST /api/packages/{id}/save-and-deploy` | Atomically saves `settings` as `{id: {managed, value}}` and deploys a new revision. Supply `expected_revision` equal to the loaded edit token `edit_revision` (null for a new package), and `expected_impact` from the preview. An optional `name` renames the package. |
| `DELETE /api/packages/{id}` | Deletes an unassigned package. Send a JSON body with `expected_revision` equal to the loaded `edit_revision` (null for a new package). A stale edit revision or a current group assignment returns 409, with `code: "package_assigned"` for the assignment conflict. |
| `GET`, `POST /api/group-package/deploy?name=...&package_id=...` | GET previews the deployment scope and whether it uses the current deployed version. An empty `package_id=` previews clearing management for the group and sets `clear` to true. The preview includes the current deployment's `wifi_mode`. POST accepts `expected_impact` from the preview, commits the group reference and any new deployment revision together, and returns the committed `GROUP_LIST` snapshot. A package that has never been deployed returns 409. |
| `POST /api/package-retry` | Requests Retry for a currently assigned and online `device_id` with its current `package_id` and `revision`. |
| `CONFIGURATION_POLICY` | Server to canonical `configuration_packages_v1` or `configuration_summary_v1` clients. Includes `package_id` and the group's active deployment `revision` (a null pair means no effective deployment for the client). Package-capable clients receive managed `settings` and explicit `retry_id` values. Clients with summary capability also receive nullable `group_name` and `deployed_at_ms` (Unix epoch milliseconds). Summary-only clients receive empty `settings`. For a managed venue ZIP, clients advertising `configuration_lbe_map_v1` receive the same-origin `lbe_map_download` path and `lbe_map_token` bearer credential outside `settings`. |
| `REGISTER` and `CONFIGURATION_STATE` | The secret-free `configuration_state` has `package_id`, `revision`, `status` (`applying`, `complete`, `interrupted`) and per-setting `results`. A missing `startupApp` reports `status: "waiting"` and `reason: "APP_NOT_INSTALLED"` after PICO accepts the default Home setting. A disabled `startupApp` reports `status: "failed"` and `reason: "APP_DISABLED"`. Both report the requested package name as `value`. A `complete` attempt may contain a waiting result. For `temporaryPlayBoundary`, `waiting` with `BOUNDARY_RESTART_PENDING` means the headset will verify the requested boolean after restart. `BOUNDARY_MAP_REQUIRED` blocks an operation when the selected active map cannot be confirmed. `BOUNDARY_RETRY_REQUIRED` requests operator confirmation for the first boundary change after recovery. `BOUNDARY_READBACK_MISMATCH` reports a handled revision whose current value differs. Successful IPD calls report `ACCEPTED_UNVERIFIED`. Clients report `MAP_ACTIVE_VERIFIED` only after confirming LBE On and the requested ZIP. While the report is unknown, including before restoring a cached attempt, the client omits the field in `REGISTER` and sends no `CONFIGURATION_STATE` update. An explicit null clears the previous report after a durable release or when a durable first assignment is waiting for application. |
| `REGISTER` and `WIFI_CONNECTION` | A canonical client reports `current_wifi` as `{ssid, bssid}` or null. The BSSID may be null. The headset samples while connected every 30 seconds. The server exposes the current connection in `DEVICE_LIST` for that session. |
| `REGISTER` and `WIFI_STATE` | The device reports Wi-Fi readiness and monitoring in `wifi_state` with `busy`, `available`, `unavailable_reason` and `priority_monitor`. A repeated registration refreshes both reports when supplied. |
| `GROUP_LIST` and `DEVICE_LIST` | Group messages expose membership, package summaries, assignments, active deployments, and the snapshot's `server_instance_id` and `revision`. Each deployment's `wifi_mode` is `priority`, `android_selection`, or null when Wi-Fi is unmanaged. Online device rows expose package support and the latest report. An offline row is last-known. |

#### Registry storage

The private `device_registry.json` stores `packages` and each group's `members`,
`package_id`, and optional
`deployment_revision` and `deployment_at_ms`. The group time is written together
with its scoped revision. Shared publication replaces scoped revisions and times
with the package's new `published_revision` and `deployed_at_ms`. Wi-Fi
passwords are plaintext in the registry and its backups. Registry writes sync
the temporary file before atomically replacing the saved file.

- The released `{"groups": {name: [device_id]}}` format is migrated to the
  package format with no packages. A device in several groups stays only in
  the first by name, and each removed membership is logged. The server first
  copies the file to `<registry>.<YYYYMMDD-HHMMSS>-<unique-id>.bak` with private
  permissions. If the backup fails, the migration is not written and packages
  stay unavailable. Its read-only roster preserves the original memberships for bulk operations.
- The package catalog uses version 3. If a catalog has an unsupported version,
  the server preserves the saved data and reports that packages are unavailable.
- If the registry cannot be read, the server leaves the file unchanged, saves
  no changes for that session, and the console shows a warning.

Package and group deploy conflicts include a `code` field. The console uses
`revision_conflict` and `deployment_targets_changed` to request a new review,
and displays the map recovery instruction for `map_unavailable`.

Upgrade the server and client together and reload open consoles.

## Building the MDM Client

### Build from CLI

```bash
cd mdm-client
./build.sh                # prod debug (default)
./build.sh release        # prod release
./build.sh debug dev      # dev debug   — separate discovery port (see below)
./build.sh release dev    # dev release
```

Usage: `./build.sh [debug|release] [prod|dev]` (defaults: `debug prod`).

The generated APK is output to `mdm-client/app/build/outputs/apk/<flavor>/<type>/`,
e.g. `apk/prod/debug/app-prod-debug.apk` or `apk/dev/debug/app-dev-debug.apk`.

Gradle properties, for self-update testing (see [Client Self-Update](#client-self-update)):

| Property | Default | Purpose |
|---|---|---|
| `-PversionCodeOverride=N` | `versionCode` in `app/build.gradle` | Push a strictly-increasing `versionCode` without editing the file |
| `-PversionNameOverride=S` | `versionName` in `app/build.gradle` | Label a one-off build |
| `-PguardVersionCodeOverride=N` | `versionCode` in `guard/build.gradle` | Same, for the guard app (`./gradlew :guard:assembleDebug`) |
| `-PguardVersionNameOverride=S` | `versionName` in `guard/build.gradle` | Same, for the guard app |
| `-PguardClientPackageOverride=P` | `com.styly.mdmclient` | Point the guard at a package that does not exist, to exercise stand-down/self-destruct without uninstalling the real client |
| `-PguardSelfDestructGraceMsOverride=N` | `600000` (10 min) | Shorten the self-destruct grace for that test |
| `-PguardDeadmanMsOverride=N` | `3600000` (60 min) | Shorten the guard's deadman-alarm interval for that test |

### Build from Android Studio

1. Open the `mdm-client/` directory in Android Studio.
2. Run `Build → Build Bundle(s) / APK(s) → Build APK(s)`.

### Install the APK

```bash
adb install mdm-client/app/build/outputs/apk/prod/debug/app-prod-debug.apk
```

> **Dev Container:** A ready-to-use build environment is provided via [Dev Containers](https://containers.dev/). Open this repository in VS Code with the Dev Containers extension (or GitHub Codespaces) and all prerequisites (JDK 17, Android SDK 33, build-tools, Gradle) are set up automatically — no local installation needed.

## Running a Dev Environment Alongside Production

Only one production server may exist per LAN (clients connect to the first server
that answers discovery). During development you often want a separate dev server and
dev client on the **same** network without disturbing production. The `dev` build
flavor and a pair of server environment variables isolate the two by using different
ports, so neither environment discovers the other.

| Environment | Discovery port | WebSocket port | Client build (label) |
|---|---|---|---|
| Production (default) | 7071 | 7070 | `prod` flavor — "STYLY-MDM Client" |
| Development (`dev` flavor) | 7081 | 7080 | `dev` flavor — "STYLY-MDM Dev" |

Both flavors share the applicationId `com.styly.mdmclient`, so they **cannot be
installed at the same time** — installing the dev build replaces the production build
on a device. Run the dev client on a dedicated test device, or accept that it replaces
production while you test. An in-place replacement retains the last assignment and managed
Wi-Fi state. An offline OS boot can reapply the prior environment’s settings before the
new server delivers its assignment. Isolation between the two environments is purely by port, so
a dev client/server never discovers a production one even on the same LAN.

**Dev server** — start with the `dev` argument, which sets the dev ports for you:

```bash
cd mdm-server
./run.sh dev      # dev ports (7081 / 7080); ./run.sh (or "prod") uses production ports
```

`run.sh dev` simply exports `MDM_DISCOVERY_PORT=7081` / `MDM_WS_PORT=7080` before
launching the server (`python -m styly_mdm`). You can still set those variables
yourself if you prefer. When unset, the server falls back to the production ports,
so production startup is unchanged.

**Dev client** — build the `dev` flavor:

```bash
cd mdm-client
./build.sh debug dev      # or: ./build.sh release dev
adb install app/build/outputs/apk/dev/debug/app-dev-debug.apk
```

The dev APK keeps the production applicationId `com.styly.mdmclient` and only changes
its label to **STYLY-MDM Dev**, so installing it replaces the production build on a
device (they share a package name and cannot coexist). It broadcasts on the dev
discovery port (7081) and uses 7080 as its fallback WebSocket port. The dev client
ignores port 7070 in saved manual addresses, cached URLs and discovery replies.
An ignored manual address triggers auto-discovery, and the dev client can still
use other ports for a custom development server.

The ports come from `BuildConfig` fields defined per flavor in
`mdm-client/app/build.gradle` (`DISCOVERY_PORT`, `DEFAULT_WS_PORT`).

An in-place replacement requires the same signing key. To switch signing keys,
uninstall the current build, install its replacement, and grant the required
permissions again. See [Wi-Fi provisioning](WIFI_SETTINGS.md#provisioning).

### Filtering and selecting devices

The main Devices list has a **name filter** (matches the device name/label), a **sort** by
device name (ascending/descending, toggled from the Device column header), and an **Any /
Online / Offline** status filter beside the name input. Together they let an operator narrow a
large fleet — e.g. to the currently-online subset — and select all of the narrowed rows at
once. `Online` means `status === 'online'`, the same predicate as `getOnlineIds()` and the
STATUS column's "Online" text, so filtering to Online then selecting all yields a set that
dispatch does not trim as offline. `Offline` is the complement (`updating` / `retiring` /
`retired` devices count as offline), so Online and Offline partition the list. The three
controls compose. They apply to the main Devices list only, not the Manage Groups picker.

The filter never hides a **selected** device: the visible set is `matching ∪ selected`, so a
device staged for a command always has a row, and the header select-all cannot report a state
that is untrue of the whole selection. A row kept only because it is selected (it no longer
matches the name or status filter) is marked with an amber wash so it stays distinguishable
from a genuine match. The Manage Groups picker is unaffected — it filters strictly by query,
because group membership is a durable roster rather than a set of pending command targets.

A consequence worth knowing: selecting a group stages every member, so a filter applied
afterwards cannot narrow it — the members stay on screen, marked. That is deliberate, since
those members are exactly what an action would dispatch to.

Shift-click range selection is shared by the main Devices list, Push/Sync devices in Needs
attention, and provisional connection checkboxes; each keeps its own selection and anchor.
It applies the clicked checkbox's next state to the inclusive range in the current displayed
order. If the anchor is no longer displayed, the click toggles only that row and makes it the
new anchor. Clearing or crossing the relevant tab boundary resets that panel's selection and
anchor; select-all resets its anchor as well, and choosing a group resets the Devices anchor.
On Devices, ranges include selected rows kept visible by filters, and selection updates
controls in place without rebuilding the list. Ordinary clicks skip sorting; Shift-click
prevents page text selection. See [Push / Sync jobs](PUSH_JOBS.md) for the bulk action scope.

### Seeding dummy devices for UI testing

`mdm-server/scripts/seed_dummy_devices.py` populates a **running** server with fake
devices, so you can exercise console UI that only matters at scale — the Manage Groups
device list scrolling and the Devices-list filter/sort controls described above. It is a
dev-only helper and is not shipped in the wheel.

It registers through the live `/ws/device` WebSocket rather than editing
`device_registry.json`, because a running server owns that file: any register/battery/
group change triggers `save_registry()`, which rewrites the file from in-memory state
and would clobber a hand-edit. Going through the socket makes the server itself persist
the dummies.

```bash
cd mdm-server
python scripts/seed_dummy_devices.py 20            # add 20 offline dummy devices
python scripts/seed_dummy_devices.py 20 --online   # keep them connected (online) until Ctrl-C
python scripts/seed_dummy_devices.py --remove      # forget every dummy this tool created
```

The port is found by UDP discovery (so it works against a `run.sh dev` server on
7080/7081 as well as a default 7070/7071 one); pass `--port` to target it explicitly.
Repeated runs continue numbering, so counts add up; dummies use the serial prefix
`DUMMY-TEST-` (override with `--prefix`) and are removed by that prefix. Only offline
devices can be forgotten, so stop an `--online` run before `--remove`.

### Seeding a client APK for UI testing

**A server run from source holds no client APK at all.** The signed
`styly-mdm-client_<version>.apk` is placed in `styly_mdm/client/` by CI at release
time and shipped inside the *wheel*; the source tree has no such directory, so
`seed_bundled_client_apk()` has nothing to copy and `latest_client_apk()` returns
`None`. Everything driven by `CLIENT_APK_INFO` is therefore invisible from source:
the top-bar **⬇ Client APK** download link *and* the per-device **Update** button.
This is expected — on a released server (`pip`/`uvx`) both always appear.

To exercise them, put one file matching the release naming convention in the
server's `APK_DIR`. No restart is needed for the file itself, but `CLIENT_APK_INFO`
is only sent on admin connect and after an upload, so **reload the console** (or
upload through the console, which re-broadcasts it).

```bash
# A throwaway server on its own ports and its own data dir
mkdir -p /tmp/mdm-dev/apks
# any real APK will do; the name is what the server keys on. Newest dev build:
cp "$(ls -t mdm-server/apks/app-dev-debug-*.apk | head -1)" \
   /tmp/mdm-dev/apks/styly-mdm-client_v0.3.0.apk
cd mdm-server
MDM_DISCOVERY_PORT=7099 PYTHONPATH=. python -m styly_mdm \
  --data-dir /tmp/mdm-dev --port 7079
```

> **Use a separate data directory, not your everyday one.** `CLIENT_APK_INFO` feeds
> the per-device **Update** button too, so a debug-signed dev APK sitting in the data
> directory you use with real headsets makes the console offer it as a legitimate
> client update. Android rejects the install (different signing key), but the console
> shows a genuine-looking Update button for an APK that can never apply.

## Project Structure

```
STYLY-MDM/
├── mdm-server/
│   ├── pyproject.toml       # Packaging metadata (published to PyPI as styly-mdm)
│   ├── run.sh               # Dev/prod launcher (python -m styly_mdm)
│   ├── scripts/             # Dev-only helpers (not packaged)
│   │   └── seed_dummy_devices.py  # Add/remove fake devices on a running server
│   ├── styly_mdm/           # Installable package
│   │   ├── __init__.py      # Exports create_app / main
│   │   ├── __main__.py      # `python -m styly_mdm` entrypoint
│   │   ├── server.py        # Established HTTP/WebSocket handlers + CLI
│   │   ├── configuration_packages.py # Package validation, saved values, public reports
│   │   ├── wifi_settings.py # Managed Wi-Fi policy validation and sanitization
│   │   ├── push_jobs.py     # Push/Sync domain state, identity, transitions
│   │   ├── push_job_store.py    # Dedicated SQLite worker + canonical snapshots
│   │   ├── push_job_manager.py  # Transactional queue/fence/reconciliation policy
│   │   ├── push_scheduler.py    # Per-device queue + exact transfer ownership
│   │   ├── push_artifacts.py    # Job-owned work and immutable publication
│   │   ├── push_runtime.py      # Issue #91 HTTP/WebSocket compatibility adapter
│   │   ├── transfer_registry.py # Typed Install/Push transfer waiters
│   │   ├── integrity.py     # APK CD-digest + directory tree-hash (integrity reference)
│   │   └── static/
│   │       ├── index.html          # Web management console
│   │       ├── configuration-packages-v1.js # Package editor, deployments, device results
│   │       ├── group-membership.js # Membership drafts and scoped updates
│   │       └── push-jobs-v1.js     # Revisioned Push/Sync job console adapter
│   └── tests/
│       └── test_app.py      # Smoke tests
└── mdm-client/
    ├── app/src/main/
    │   ├── AndroidManifest.xml
    │   └── java/com/styly/mdmclient/
    │       ├── MdmClientApplication.kt   # Application entry point
    │       ├── MdmClientService.kt       # Foreground service; executes launch commands
    │       ├── WebSocketManager.kt       # WebSocket transport + capability registration
    │       ├── ConfigurationPackageController.kt # Assignment cache, apply worker and journal
    │       ├── PicoDeviceSettings.kt      # Scalar settings and SDK readback
    │       ├── PicoPackageAppliedNotice.kt # PICO notification after application
    │       ├── WifiSettingsController.kt # Wi-Fi application, selection and recovery worker
    │       ├── WifiLocalConnectivity.kt  # Current Wi-Fi observations and change callbacks
    │       ├── WifiManagerAdapter.kt     # Android and PICO Wi-Fi configuration APIs
    │       ├── WifiPriorityScanMonitor.kt # Scans for higher-priority networks
    │       ├── WifiSettingsModels.kt    # Wi-Fi protocol and persistent state codec
    │       ├── WifiSettingsStore.kt     # Wi-Fi state file
    │       ├── PushProtocol.kt           # Strict job-v1 wire protocol and durable codec
    │       ├── PushJobCoordinator.kt     # Application-scoped actor + single active worker
    │       ├── PushJobStore.kt           # Atomic active/outbox/receipt persistence
    │       ├── PushFilesWorker.kt        # Download, ZIP validation, extraction, apply
    │       ├── PushExecutionGate.kt      # Duplicate/busy execution ownership
    │       ├── ConnectionScheduler.kt    # Connection-window state machine (host-JVM tested)
    │       ├── ConnectionAttemptPolicy.kt # Per-window manual/auto target policy (host-JVM tested)
    │       ├── ClientConfig.kt           # Window/retry tunables + config-file overrides (host-JVM tested)
    │       ├── SettingsActivity.kt       # UI to configure server URL; shows client build; Update Journal viewer
    │       ├── ServerDiscovery.kt        # UDP broadcast server discovery
    │       ├── BundleSync.kt             # Push/sync a file bundle into a device directory
    │       ├── AndroidDirectorySync.kt  # Android directory sync for durable file publication
    │       ├── UpdateJournal.kt          # Persistent event log; survives a self-update kill
    │       ├── UpdateJournalCodec.kt     # Journal serialization (unit-tested on the host JVM)
    │       ├── InstallPolicy.kt          # Hash gate for downloaded APKs (host-JVM tested)
    │       ├── GuardLink.kt              # Client half of the mutual watch with the guard app
    │       ├── PowerCycleSchedule.kt     # Shutdown/startup times for a self-update (host-JVM tested)
    │       ├── PowerCycleTimers.kt       # Arms/disarms the PICO timing APIs (self-update fallback)
    │       └── BootReceiver.kt           # Auto-start on device boot
    └── guard/src/main/
        └── java/com/styly/mdmguard/
            ├── GuardService.kt           # Watchdog: revives a dead client via TobService
            ├── DeadmanReceiver.kt        # Alarm target that restarts the watchdog itself
            └── BootReceiver.kt           # Auto-start on device boot
```

## Native screen recording

Select **one or more headsets** (or a group) and expand **Screen recording**.
The panel displays each selected headset's native recording state and refreshes
eligible devices every five seconds while visible, measured from each response
so delayed replies still leave time to act on a fresh observation. **Start recording** is enabled
when at least one selected headset has a fresh stopped state; **Stop recording**
when at least one has a fresh recording state. Both actions are available for a
mixed selection. **Refresh recording state** requests new observations without
changing recording.

The five-second background refresh keeps the last observation on screen, so
Start/Stop stay available while it runs. A headset handles one request at a time:
a Start/Stop click that lands during a refresh is held for that headset and sent
when the refresh settles. If the refresh fails, or takes seven seconds, the held
click is not sent and the log shows a `[SKIPPED]` line. After a failed Start/Stop
the console reads the state again on the next one-second tick instead of waiting
for the next refresh.

Start/Stop sends the explicit desired state to each selected, eligible headset
with a fresh known state. A headset already in that state returns a no-op.
Offline, unsupported, busy, unknown, or stale devices are skipped and reported
individually; they do not block other selected headsets. Each request snapshots
the target IDs, and each headset keeps independent pending work, freshness,
results, and timeout handling even if selection changes or replies arrive out
of order. Videos stay on each headset. State confirmation includes the native
startup countdown and does not prove video-file integrity or playback.

Deploy both the updated server and client APK. The client advertises
`recording_control_v1` on canonical registration. Older clients, legacy identities,
provisional connections, and offline devices receive per-device failures if
addressed directly. No separate recording helper or wireless ADB is required.
Existing PICO Enterprise provisioning and authorization remain required.

The console sends `RECORDING_CONTROL` with a 32-character lowercase hexadecimal
`request_id`, a nonempty list of explicit `target_devices`, and `action` equal to
`status`, `start`, or `stop`. Wildcard and provisional-connection targets are not
accepted. The server deduplicates the supplied IDs and independently forwards
`EXECUTE_RECORDING_CONTROL` with the same batch request ID and action to each
eligible headset. Per-device dispatch errors, busy state, disconnects and timeouts
do not prevent other targets from proceeding. Bounded send tasks run outside the
admin receive loop, so a slow peer does not delay a subsequent action for a healthy
headset. A single-target list remains valid.

Each `RECORDING_RESULT` contains `status` (`success` or `fail`), `state`
(`recording`, `stopped`, or `unknown`), `changed`, and `detail`. The server adds the
canonical device ID and routes each result only to its requesting console.
Pending operations are keyed by `(request_id, device_id)`. Responses must also
match the action and original device socket. Stale results are discarded and
commands are serialized independently on each headset. A `success` result whose
state contradicts the action settles the request as a failure. The server rejects reuse
of a mutating `(request_id, device_id)` within a console connection. No command
is retried automatically; disconnects and timeouts require refreshing native state.

The client reads `/system/bin/getprop` with a two-second timeout on a worker
thread. `pvr.screen.action=record` means recording; a present empty property means
stopped. An absent property is stopped only on PUI **5.15.7** with
`com.bytedance.pico.screencapture` versionCode **100004072**, matching the source
PR's physically checked initial-idle case. All other missing or unrecognized
states fail closed. This property is firmware-specific, not a documented PICO
recording-status API; firmware changes require headset validation.

The existing ToB `pbsRecord()` API is a toggle. The client rechecks native state
before calling it and performs no operation when the requested state already
matches. It persists the latest mutating request receipt before acting, retains
that receipt across process restart, and never re-executes the same latest ID.
A persisted eight-second cooldown prevents a second toggle during an interrupted
or unconfirmed transition; already-matching requests still return a no-op. A
confirmed change releases the cooldown, so the opposite change can follow at once.
After a change that was interrupted or not confirmed, a new change can require
waiting eight seconds. The cooldown and a failed save report different messages,
and the receipt records the actual reason. The cooldown uses elapsed realtime, so
wall-clock corrections do not extend it; a reboot resets the native recording
session. Native state is checked after the toggle for at least three seconds and
for up to eight seconds. A process-wide busy guard prevents overlapping client calls. Request
receipts are bounded to the latest request rather than a durable history/job
queue; consoles generate a new ID for each deliberate action and never replay
historical commands after reconnecting.

Avoid simultaneous native headset and MDM recording inputs: the state read and
vendor toggle are separate operations. Unknown state excludes only that headset
from Start/Stop; other selected headsets with known state remain actionable.
Host tests and APK builds do not replace checking Start, repeated Start, Stop,
initial idle, reconnect, and saved playback on the target firmware.

References: [PICO Enterprise API](https://business.picoxr.com/us/doc/EnterpriseAPI-Intro)
and [source implementation](https://github.com/krispatl/IMMENSIVA-MDM/pull/2).

## WebSocket Protocol Reference

### Device identity and provisional registration (Issue #65)

Device identity is a protocol and persistence boundary. New clients use only the
lowercase GUID returned by Device-ID-Provider and set
`identity_scheme: "styly_device_id_v1"`. Hardware serials and `Build.SERIAL` are
not fallback identities. Client and server accept the Provider's `8-4-4-4-12`
hexadecimal GUID format without imposing UUID version or variant restrictions.
The client normalizes Provider output to lowercase; the wire format remains lowercase.
Previously accepted IDs remain valid, and no stored ID migration is required.
Update the server before clients that may report IDs rejected by the old validation.
The vendored Android AAR comes from the Unity package in the official
[Device-ID-Provider `v0.4.1` release](https://github.com/styly-dev/Device-ID-Provider/releases/tag/v0.4.1),
pinned to commit `cacb0d22a1ce46ceb44c9e40abefa619243ac0dd`.
`mdm-client/app/libs/device-id-provider.properties` pins its SHA-256 and the Android
`preBuild` task verifies it before compiling.

The Application-scoped resolver initially starts one
`DeviceIdProvider.getOrCreateAsync(context, 30_000, 250)` request. The first lookup
and WebSocket connection start independently. The Provider polls primary-storage
and MediaStore readiness every 250 ms until its 30-second deadline. MDM does not
register mount observers, schedule retries, or add a waiting worker thread.
While the request is pending, identity remains `Resolving` and the socket stays
provisional. Only the final result is published. Success validates and freezes the
canonical GUID for the rest of the process, then notifies listeners so the same
socket can promote to canonical registration. A Provider failure or exceptional
completion becomes `Unavailable`; timeout and readiness-cause diagnostics are
retained, sanitized and capped at 256 characters. Timeout uses the existing
`io_error` protocol status and does not introduce a new wire value.

The Provider returns the existing synchronous lookup result after its readiness
probe succeeds. Terminal results are not polled again by MDM. The permission
recovery below permits a new request only for `ACCESS_DENIED` without a mint
attempt. A timed-out in-flight lookup may still create an ID. An exceptional
completion has no Provider result, so `mint_attempted=false` means no mint attempt
was reported, not proof that no write occurred. The timeout diagnostic states this
limitation. Service teardown does not cancel the Application-scoped identity request.

Grant All Files access from the Settings screen, or provision permissions through ADB.
API 29 requires `READ_EXTERNAL_STORAGE`; API 30+ supports All Files access, or
the image-read permission appropriate to the OS version. The client does not
request runtime image permissions. Retries do not grant permissions. If an old
client does not declare the required permission, install the new APK through ADB,
then grant access before relying on remote commands.

When Settings resumes with All Files access granted, a prior `ACCESS_DENIED`
without a mint attempt is retried once automatically. If the initial request is
still pending, its eventual permission failure triggers that recovery. The UI
consumes this opportunity before retrying, so another permission failure cannot
create a retry loop. Leaving Settings clears the pending opportunity. Recovery
publishes `Resolving`, reuses the same async Provider deadline, and promotes the
existing socket on success. Requests in flight and a successful GUID are never
restarted.

Other failures and timeouts remain unavailable until the **MDM application
process** restarts. Settings **Save & Connect** only restarts the service;
WebSocket reconnection does not restart identity lookup. There is no retry button.

Provider completions are queued on the main thread, which also owns permission
recovery and listener subscription. A result reaches all listeners before the
queued permission retry can publish a newer state. Synchronous dependency linkage
failures are reported as `io_error`. The Settings error message explains granting
access and force-stopping/reopening MDM if the error remains. Startup timing
instrumentation and its external trace file export are not included in the client.

To update Device-ID-Provider: copy the released or explicitly pinned snapshot AAR
into `mdm-client/app/libs/`, update `aar`, `version`, `source_commit`, and `sha256` in
`libs/device-id-provider.properties`, then remove the superseded AAR. Compute the
lowercase hash with `(Get-FileHash <new-aar> -Algorithm SHA256).Hash.ToLowerInvariant()`
on Windows, or `shasum -a 256 <new-aar>` on macOS (use the first output field). Run
`./gradlew :app:verifyDeviceIdProviderAar :app:testDevDebugUnitTest :app:assembleDevDebug`
from `mdm-client` (use `gradlew.bat` on Windows) and commit the AAR and metadata together.

While the resolver is not ready, the socket sends a provisional `REGISTER` with a
null `device_id`, a bounded `identity` status, and the
`provisional_power_control_v1` capability when the client supports this feature. The
server stores that status only in `provisional_connections`, keyed by the live
WebSocket, and issues a random `connection_id` for that live socket. It is never
written to `device_registry.json` or Push state and has no normal device, group,
label, startup-app, install, or Push affordance. The console exposes supported
entries only in the dedicated **Need attention** tab, where the connection can be
selected for Reboot or Power off. Admins receive complete
`PROVISIONAL_CONNECTION_LIST` snapshots. Disconnect removes the row and invalidates
the connection ID.

When the resolver becomes ready, the same socket sends a canonical `REGISTER`.
The server removes its provisional entry and installs the canonical owner without
an `await` between those mutations, preserving newest-registration-wins semantics.
The server rejects a later GUID change or downgrade to provisional. All later
device frames are attributed to the server-side socket owner; a payload-supplied
`device_id` cannot replace it. The Push session becomes schedulable only after the
server has sent `REGISTERED`, and the client ignores commands and does not start
battery telemetry until that acknowledgement arrives.

This is a breaking identity and command-policy change. Deploy the server before
new clients. Both scheme-less serial clients and GUID clients are always accepted;
there is no registration mode or mandatory database reset. Legacy serial clients
can only receive APK installation/update commands (including MDM self-update).
Launch, power, uninstall, startup-app, verification, and Push/Sync commands require
a registered GUID client. Automatic post-update verification is also skipped for
legacy identities. Mixed selections skip legacy devices for normal commands;
Push job creation rejects legacy targets. Provisional sockets remain status-only
except for capability-gated Reboot and Power off. They cannot receive APK updates or
any other command, and an older client without the provisional power capability is
shown as requiring a client update and cannot be selected.

Use the existing APK update action to replace old clients. A successful replacement
registers its GUID as a new device; labels, groups, and Push history are not migrated.
The new client reports any startup-app setting retained locally. The old serial row
remains until explicitly forgotten. An old identity that does not return is reported
as `untracked`, not proof of update success. Back up the data directory before any
optional cleanup; no reset is needed for normal operation.

Before upgrading the server, finish pending Push/Sync jobs targeting serial IDs
with the previous server. After upgrading, those assignments cannot resume on
serial clients or transfer to a new GUID. Existing queued assignments may remain
pending; retain them as old records and create a new job for the registered GUID
if the files still need delivery. Do not treat the old job as completed or reset
the database merely to upgrade a client.

The live device record owns the single `registration_ready` flag: the registration
path sets it only after sending `REGISTERED` to the current owner, and disconnect
clears it. Push dispatch and normal commands share `device_policy.command_allowed`;
missing fields deny access. Socket ownership is checked again at the final send.
The resolver uses one start-once guard and publishes one terminal result; a
successful result carries only the GUID. Registration acknowledgement checks the
current registered owner directly, independently of APK command permissions.

Network-loss cancellation resets the client connection state and stops battery
telemetry. Registration flags are bound to the socket under one lock, so a delayed
ACK cannot acknowledge its replacement. Push result replay also checks the socket
token on the coordinator actor before starting. Provisional acknowledgement status
is published on the connection handler only if its socket still owns the connection. The console keeps unresolved
identities out of the normal device list: `Needs attention` shows their count, and
the selected tab shows each status and diagnostic with wrapping for long text,
plus whether Device ID creation was attempted when reported by the provider.
Device IDs in the console and group editor can be clicked to copy the full ID.
Canonical GUIDs remain shortened to eight characters; legacy serials remain full.
The copy control reports success or failure without changing device selection or
group membership. LAN HTTP uses a clipboard fallback; if copying is blocked, a
prompt exposes the full ID for manual copying.
Registering devices display `Registering…` without a Forget action and remain
ineligible for commands until registration completes. Launch, power, Uninstall,
Retire, Startup, verification, and Push/Sync controls require at least one selected
online canonical device. Selecting only offline or legacy devices disables those controls instead of sending an
operation that only logs skipped targets; APK installation remains available to
eligible online legacy devices.

All command sends verify the current acknowledged owner. Registering sockets are
not actionable. Existing legacy registry records and group members remain loadable,
including after admin metadata edits and a server restart.

Physical PICO checks remain necessary for missing permission, restart behavior,
and a separate-UID MDM/Unity first-mint race; host tests cannot prove those MediaStore
and firmware behaviors.

Transport note: `/ws/admin` intentionally does not negotiate per-message
compression as a workaround for the Chrome-to-server reserved-bit failure
documented in PR #82. `/ws/device` keeps compression enabled for device traffic.

### Device → Server

| Message type | Description |
|---|---|
| `REGISTER` | Sent on connect and again on the same socket when a provisional identity becomes Ready, or when a registered job-v1 client's durable Push state becomes available or unavailable (the server refreshes Push state in place and keeps the `session_id`). New clients set `identity_scheme: "styly_device_id_v1"`; `device_id` is the lowercase Provider GUID when ready, or `null` with `identity: {state: "provisional", status, diagnostic, mint_attempted}` otherwise. A client that supports Need attention power control also sends `capabilities: ["provisional_power_control_v1"]` on the provisional registration. `status` is `resolving`, `access_denied`, `io_error`, or `unsupported_api`; `diagnostic` is a single-line string bounded to 256 characters, and `mint_attempted` is a boolean indicating whether the provider attempted to create an ID (`false` while resolving). Scheme-less legacy clients send their serial as `device_id`. Canonical job-v1 registrations also send `process_instance_id` (UUIDv4), `capabilities: ["push_job_id_v1", "push_resume_v1"]` when durable Push state is available, `push_state.status` (`available` or `unavailable`), and `push_runtime.active` (exact active/interrupted identity, dispatch revision, phase, and validated offset or `null`). A missing durable file initializes empty; malformed receipt records preserve the file and report `unavailable` until repaired or restored; other unparseable state is deleted and reported once as `push_state.reset` (`reason`, single-line `detail`); read or save failures report `unavailable` while the client retries by itself (see [Push / Sync jobs](PUSH_JOBS.md#durable-state-recovery)). `unavailable` is never authoritative absence. Capability parsing is all-or-nothing: lists exceeding 32 entries or containing an invalid entry produce no capabilities. Capabilities are never inferred from a version number. |
| `BATTERY_UPDATE` | New clients send battery telemetry after canonical `REGISTERED`. Fields: `level` (integer 0-100), `charging` (boolean), `timestamp` (epoch seconds). The server attributes the message to the current socket owner; new clients do not send `device_id`. |
| `LAUNCH_RESULT` | Result of an app launch. Fields: `status` (`success`/`fail`), `package_name`, `error` (optional) |
| `DELETE_APP_RESULT` | Result of a remote app uninstall — exactly one per `EXECUTE_UNINSTALL`. The client survives it, so this always arrives (unlike `SELF_UNINSTALL_RESULT`). Fields: `status` (`success`/`fail`), `package_name`, `error` (optional), `result_code` (optional), `startup_app_cleared` (optional; reports what the device did — the server decides from its own record, see below). See [Remote App Uninstall](#remote-app-uninstall). |
| `REBOOT_RESULT` / `POWER_OFF_RESULT` | Acknowledgement of a power command. `status` is `accepted` (the client received it and flushed this before invoking the SDK — a successful reboot/shutdown tears down the socket first, so no `success` is ever sent) or `fail` (the SDK rejected the call, so the device stayed up to report it). Fields: `status`, `error` (optional), and `connection_id` for a provisional socket. Provisional results never carry `device_id`; the server forwards them only while that exact connection remains live. See [Remote Power Control](#remote-power-control). |
| `INSTALL_PERMISSION_RESULT` | Post-install verification. Fields: `apk_filename`, `permission_id`, `permission_status`, `permission_detail`. Forwarded to admins independently of the transfer slot. |
| `INSTALL_RESULT` | Result of an APK install. Optional `permission_status` and `permission_id` describe [grant verification](#quick-install-permission-grants). Fields: `status` (`success`/`fail`), `apk_filename`, `result_code` (optional), `error` (optional) |
| `DOWNLOAD_COMPLETE` | Install/legacy: the existing post-download signal. Job-v1 Push: an exact `job_id`, `attempt`, and `artifact_id` checkpoint emitted only after exact-size/basic ZIP/path validation; it **does not** release the network slot. |
| `PUSH_JOB_ACCEPTED` / `PUSH_JOB_REJECTED` | Exact command acceptance after the client durably persists active state, or a duplicate-safe rejection (`device_busy`, `client_persistence_unavailable`, `version_mismatch` (older server), malformed identity, destination/artifact conflict). A persistence rejection keeps the MDM process alive but starts no worker. Fields include `job_id`, fixed `attempt=1`, and current phase/reason. |
| `PUSH_TRANSFER_COMPLETE` | Job-v1 post-SHA-256 checkpoint. Fields: `job_id`, `attempt`, `artifact_id`, cumulative exact `received_size` including a validated resume prefix. It follows `PUSH_PHASE validating` and accepts an exact reconciling assignment if that phase was lost. |
| `PUSH_PHASE` | Job-v1 phase transition. `phase=validating` carries `artifact_id` and is sent after all bytes arrive but before SHA-256; it releases the HTTP slot and stops the 60-second write watchdog. `phase=applying` follows artifact and destination validation. Both carry `job_id` and `attempt`. |
| `PUSH_RECONCILE_REPORT` | Exact `active`, `absent`, or `interrupted` answer to a server reconciliation request. A resumable interrupted report proves `artifact_id`, immutable dispatch `revision`, and local `validated_offset`; missing or mismatched identity is never requeued. Exact late reports can recover only a still-owned reconciliation timeout under the retention/supersession guards in `PUSH_JOBS.md`, always requiring fresh Resume. `server_lease_revoked` maps to the per-device `download_interrupted` Resume gate. `absent` is sent only in response to that request. |
| `PUSH_FILES_RESULT` | Durable terminal result. Job-v1 fields: `job_id`, fixed `attempt=1`, `status`, `dest_path`, success counts or `failure_code` + `detail`. The client retains it until a matching accepted or permanent-rejection ACK and can replay the bounded completed receipt during exact reconciliation. |
| `VERIFY_APK_RESULT` | Result of an APK integrity check. Fields: `package_name`, `found` (boolean), `size`, `cd_sha256`, `full_sha256`, `version_code`, `version_name`, `signer_sha256`, `error` (optional). Absent hash/version fields when `found` is false. |
| `VERIFY_DIR_RESULT` | Result of a directory integrity check. Fields: `path`, `found` (boolean), `tree_hash`, `file_count`, `total_size`, `manifest` (optional array of `{relative_path, size, sha256}`, omitted above a cap), `error` (optional) |
| `SELF_UPDATE_STARTING` | The client's last words before the silent installer kills its process for a self-update: tells the server to treat the coming disconnect as `updating`, not `offline`. Fields: `correlation_id`, `target_version_code`, `current_version_code`, `package_name`, `apk_filename`. See [Client Self-Update](#client-self-update). |
| `SELF_UNINSTALL_STARTING` | The client's last words before uninstalling itself for a retire: tells the server to treat the coming disconnect as `retiring` and to read permanent silence as success. Fields: `correlation_id` (echoed from `EXECUTE_SELF_UNINSTALL`), `package_name`, `version_code`. See [Device Retirement](#device-retirement). |
| `SELF_UNINSTALL_RESULT` | Only ever a failure report — a successful self-uninstall leaves no process to send anything. Fields: `correlation_id`, `status` (always `fail`), `detail`, `result_code` (optional) |

### Server → Device

| Message type | Description |
|---|---|
| `EXECUTE_LAUNCH` | Launch an app. Fields: `package_name`, `extra` |
| `EXECUTE_UNINSTALL` | Silently uninstall an app (`pbsControlAPPManger` / `PACKAGE_SILENCE_UNINSTALL`). Fields: `package_name`. The client refuses its own and the guard's package, and clears the startup app first when the target is it. See [Remote App Uninstall](#remote-app-uninstall). |
| `EXECUTE_REBOOT` / `EXECUTE_POWER_OFF` | Reboot or power off the device immediately via the PICO advanced device-control API (`pbsControlSetDeviceAction`). Canonical targets receive no fields; provisional targets receive their exact `connection_id` and only a capability-gated client may accept the command. See [Remote Power Control](#remote-power-control). |
| `EXECUTE_INSTALL` | Download and install an APK. Fields: optional `grant_permissions`, `apk_url`, `apk_filename`, plus `full_sha256` + `cd_sha256` (reference hashes of the file being dispatched; present only when the APK is a local upload in `apks/`). The client verifies the download against `full_sha256` before installing; a **self**-update is refused outright when the hashes are absent. |
| `REGISTERED` | Server acknowledgement after ownership/capability processing. Field: `session_id`. The client then enables command handling, starts battery telemetry, and replays its current durable interruption and pending terminal outbox. |
| `REGISTERED_PROVISIONAL` | Acknowledges a provisional registration or status update. Fields: server-issued `connection_id`. After this ACK, a client with `provisional_power_control_v1` may accept only `EXECUTE_REBOOT` and `EXECUTE_POWER_OFF` carrying the same ID; battery telemetry, Push, and all other commands remain disabled until canonical registration completes. |
| `EXECUTE_PUSH_FILES` | Push-job fields: `job_id`, fixed `attempt=1`, immutable per-device dispatch `revision`, immutable `artifact_id`, absolute `artifact_url` with an in-memory assignment `lease` token, exact size/SHA-256/strong-ETag metadata, destination, and server-derived `delete_extras`. Every job target must advertise `push_job_id_v1` and `push_resume_v1`, regardless of artifact size. A resumed command keeps the original dispatch revision and gets a new lease token. Commands without job-v1 identity are not admitted as job targets. Identity-less live Push commands are rejected. Safety-critical fields that are present require their exact JSON types. |
| `PUSH_RESULT_ACK` | Terminal-result disposition. Fields: exact identity, `accepted`, committed `revision` when a local canonical job exists, and on rejection `reason` plus `retryable`. The client retains retryable results; accepted or permanently rejected results leave the pending outbox while remaining in bounded dedupe receipts. |
| `PUSH_RECONCILE_REQUEST` | Requests exact status for one or more `{job_id, attempt, artifact_id}` identities. It never directly clears a fence. |
| `PUSH_RESUME_REJECTED` | Permanently rejects one exact interrupted resume identity (`job_id`, `attempt`, `artifact_id`, immutable dispatch `revision`). The client durably clears only that matching active record, removes its job-owned work, and replies with an `absent` reconciliation report. |
| `EXECUTE_VERIFY_APK` | Compute `size` + Central-Directory digest (plus diagnostics) for an installed package. Fields: `package_name` |
| `EXECUTE_VERIFY_DIR` | Compute a manifest + tree hash for a device directory (shared storage only). Fields: `path` |
| `EXECUTE_SELF_UNINSTALL` | Uninstall the guard, announce `SELF_UNINSTALL_STARTING`, then silently uninstall the client itself (venue handover). Fields: `correlation_id` (server-generated per device, echoed back by the announcement) |

### Admin → Server

| Message type | Description |
|---|---|
| `LAUNCH_APP` | Launch an app on target devices. Fields: `target_devices` (list of device IDs or `["*"]`), `package_name`, `extra_data` |
| `DELETE_APP` | Uninstall an app from target devices (the console gates it behind a confirmation). Fields: `target_devices` (list of device IDs or `["*"]`; online devices only), `package_name`. STYLY-MDM's own packages are rejected — `RETIRE_DEVICE` is the only sanctioned way to remove the client. See [Remote App Uninstall](#remote-app-uninstall). |
| `REBOOT_DEVICE` / `POWER_OFF_DEVICE` | Reboot or power off target devices (the console gates both behind a shared confirmation). Normal targets use `target_devices` (list of device IDs or `["*"]`; online devices only). Need attention targets use `target_connections` (a non-empty list of server-issued connection IDs) instead. The two fields cannot be combined; `target_connections` rejects empty arrays, duplicates, and wildcards, and never falls back to normal-device resolution. Only these two message types may contain `target_connections`. See [Remote Power Control](#remote-power-control). |
| `INSTALL_APK` | Install an uploaded APK on target devices. Fields: optional `grant_permissions`, `target_devices` (list of device IDs or `["*"]`), `apk_url`, `apk_filename` |
| `PUSH_FILES` | Push-job flow: `job_id`, optional `target_devices` for scoped Resume, and optional opaque `request_id` for response correlation; the server reads mode, destination, and immutable artifact metadata from SQLite. Every target must support `push_job_id_v1`; the legacy job fallback is disabled. Identity-less requests receive an explicit error. |
| `CANCEL_PUSH_JOB` | Withdraw unsuccessful candidates or persist cancellation for eligible paused/unresolved assignments. Fields: `job_id`, optional `target_devices` and opaque `request_id`; missing targets means all job assignments are considered. A live HTTP lease is revoked, while device ownership remains until exact cleanup or terminal evidence. |
| `RETRY_PUSH_DEVICES` | Create a new job for explicitly selected unsuccessful online targets using the retained artifact. Fields: `job_id`, required nonempty `target_devices`, idempotent `client_request_id` bound to the source job and target set. Offline targets remain eligible. Requests without targets are rejected. Replaces `RETRY_FAILED_PUSH_JOB`, which is rejected; restart the server and reload consoles together. |
| `RECONCILE_PUSH_DEVICE` | Re-requests exact reconciliation for a fenced device. Field: `device_id`. It cannot force-clear state or a fence without matching client/process evidence. |
| `VERIFY_APK` | Verify an installed package against a local reference on target devices. Fields: `target_devices`, `package_name`. The reference (`size` + CD digest) is computed and compared in the browser and is **never** sent to the server. |
| `VERIFY_DIR` | Verify a device directory against a local reference on target devices. Fields: `target_devices`, `path` (absolute, within shared storage). |
| `GET_DEVICE_LIST` | Request the current device list |
| `GET_GROUP_LIST` | Request the current group and configuration package snapshot. |
| `CREATE_GROUP` | Create a new, empty device group. Fields: `name` |
| `RENAME_GROUP` | Rename a group, preserving its members. Fields: `name`, `new_name` |
| `DELETE_GROUP` | Delete a group and release its package assignment. Devices keep their existing setting values. Fields: `name` and optional `expected_snapshot` with `server_instance_id` and group list `revision`. A changed snapshot requires a new confirmation. |
| `UPDATE_GROUP_MEMBERS` | Edit only selected members of an existing group. Fields are `name`, `add` (device IDs with a registry record mapped to their expected current group, or null for unassigned), and `remove` (device IDs expected to belong to `name`). Offline devices in the registry are supported. The console includes `expected_deployments`, a map of affected group names to effective revision UUIDs or null. A changed deployment, changed owner or missing added device rejects the whole edit. Older callers may omit the deployment guard. Existing members without registry records may be removed. |
| `RETIRE_DEVICE` | Make target clients uninstall themselves (remotely irreversible — the console gates it behind its heaviest confirmation). Fields: `target_devices` (list of device IDs or `["*"]`; online devices only). See [Device Retirement](#device-retirement). |

### Admin HTTP API

| Endpoint | Description |
|---|---|
| `POST /api/apks` | Multipart upload with field `apk`. Returns `apk_url`, `apk_filename`, and `size`. |
| `GET /apks/{filename}` | Serves uploaded APK files to devices on the LAN, and backs the console's top-bar client-APK download link (see the client-APK download note below). |
| `POST /api/push-jobs` | Validate a canonical request and commit `job_id` + per-device rows before any upload bytes. `client_request_id` makes identical replay idempotent; conflicting reuse is 409. |
| `POST /api/push-jobs/{job_id}/upload` | Job-owned multipart upload, measured limits, packaging, fsync + atomic immutable artifact publication, then `ready`. |
| `GET /artifacts/{artifact_id}?lease=...` | DB-resolved immutable job-v1 ZIP with identity encoding, `Accept-Ranges: bytes`, stable SHA-256 strong ETag, and an in-memory token scoped to the assignment's transfer slot. Supports full `200`, open-ended `Range: bytes=N-` as `206`, exact-ETag `If-Match` failure `412`, and `416` with `Content-Range: bytes */T` for an unsatisfiable range. The job client never sends a range from a complete local file, so it always rejects `416`. A missing or revoked job-v1 token returns `409` with `X-Push-Lease-Status: revoked`; server restart invalidates all such tokens. An expired tombstoned identity remains unavailable and is never reused. |
| `POST /api/bundles` | Removed upload flow: returns HTTP 410; use the Push job API. `/bundles/` is no longer served. |

`POST /api/apks` returns the URL used by **Install APK**. When the upload request
uses a loopback address (`127.0.0.0/8`, `::1`, or `localhost`, case-insensitive and
with an optional trailing dot), the server substitutes the sole IPv4 address
returned by `get_local_ip_addresses()`, if there is exactly one. This prevents
headsets from trying to download from their own loopback interface when an operator
opens the console locally. The request scheme and port are preserved; explicit
non-loopback IPs and hostnames are retained. Address lookup runs outside the event
loop so hostname resolution cannot block WebSocket processing.

With zero or multiple candidate addresses, the request host is retained rather
than choosing an interface arbitrarily. Open the console using the server address
reachable by the headsets in that case. The lookup is best-effort hostname
resolution, not a reachability check. This fallback applies only to APK upload
responses: **Update Client**, **Push Files**, and **Sync Folder** still require a
device-reachable console address.

### Server → Admin

| Message type | Description |
|---|---|
| `SERVER_INFO` | Server identity, sent once on connect (before the first `DEVICE_LIST`). Fields: `version` (the `styly_mdm` package version; the console renders it next to the `STYLY-MDM` brand in the top bar. Its `major.minor` is the compatibility reference — and the top-bar value itself turns red when a live client is on a *newer* `major.minor` (i.e. the server is the one lagging). See the compatibility note below). |
| `CLIENT_APK_INFO` | The newest styly-mdm-client APK the server holds, sent on connect (right after `SERVER_INFO`, before `DEVICE_LIST`) and re-broadcast after every APK upload. Field: `apk` = `{filename, url, version}` or `null`. Drives the per-device and bulk **Update** buttons and the top-bar client-APK download link (see the notes below). |
| `DEVICE_LIST` | Current list of known devices. Fields: `devices` (array; each entry carries `identity_kind` (`canonical` for Provider GUID / `legacy` for serial ID), `status` (`registering` while registration bookkeeping is incomplete, including briefly after the device acknowledgement / `online` / `offline` / `updating` — while a self-update's recovery is in flight — / `retiring` — announced a self-uninstall, awaiting the retire window — / `retired` — terminal, persisted after a successful retire), `version_code` / `version_name` (the client build, when known — the console renders it as a right-aligned badge per row, or `unknown` for clients that predate version reporting; a *stable-online* client whose `version_name` trails the server on `major.minor` is flagged red as needing an update — the reverse case, a client *ahead* of the server, reddens the top-bar server version instead. `updating` and offline rows are exempt, and the check is skipped only when the server version is the `0.0.0` untagged/not-installed fallback), and `push_state_status` (`available` / `unavailable` for a connected client, `null` otherwise; live only, never persisted in the registry), and may include optional `battery`: `{level, charging, last_seen}`) |
| `PROVISIONAL_CONNECTION_LIST` | Complete replacement snapshot of live unresolved connections, sent on admin connect and when provisional state changes. Field: `connections` (array of `{connection_id, model, ip, version_code, version_name, identity_status, diagnostic, mint_attempted, capabilities, power_control_supported, connected_at, last_status_at}`). `identity_status` uses the provisional `REGISTER` status values; `mint_attempted` is a boolean, and both timestamps are epoch seconds. `connection_id` identifies only the current live socket; it is not a device ID, IP, or row number, is not persisted or grouped, and disappears on promotion or disconnect. `power_control_supported` is false for clients that need an update. |
| `LAUNCH_SENT` | Confirmation that commands were dispatched. Fields: `package_name`, `sent_count`, `target_count` |
| `DELETE_APP_SENT` | Confirmation that uninstall commands were dispatched. Fields: `package_name`, `sent_count`, `target_count` |
| `REBOOT_SENT` / `POWER_OFF_SENT` | Confirmation that reboot/power-off commands were dispatched. Fields: `sent_count`, `target_count`, and `target_connections` when the request used provisional connections. |
| `INSTALL_SENT` | Confirmation that an install job was accepted (dispatch is throttled and runs in the background). Fields: `apk_filename`, `apk_url`, `target_count`, `max_concurrent` |
| `INSTALL_PROGRESS` | Live progress of a throttled install job, broadcast on each transfer-slot transition. Fields: `apk_filename`, `apk_url`, `total`, `queued`, `transferring`, `transferred`, `failed`, `done` (boolean, `true` on the final update) |
| `INSTALL_DEVICE_STATE` | Per-device companion to `INSTALL_PROGRESS`: names the devices that just entered a state, so the console can label each row instead of showing the whole target set as installing. Fields: `device_ids` (array), `state` (`queued` / `transferring` / `installing` / `updating` / `success` / `fail` / `untracked`; `untracked` means a legacy identity did not return and any successful GUID replacement is intentionally treated as a new device), `apk_filename`, `detail` (failure reason or handoff note; may be empty) |
| `PUSH_JOBS_SNAPSHOT` | Sent after the normal initial admin metadata. Contains every non-terminal job, bounded recent terminal jobs, and fence-visible metadata as a complete replacement snapshot. Updates that race ahead of it on the same connection are buffered and revision-merged by the console. If this initial snapshot cannot be sent, the server closes that admin socket so the existing reconnect loop requests a fresh snapshot instead of buffering forever. |
| `PUSH_JOB_UPDATED` | Canonical full snapshot after a committed mutation. A single server publisher coalesces pending revisions per `job_id`; console state merges only monotonically newer revisions. |
| `PUSH_FILES_SENT` | Job dispatch/resume acknowledgement. Fields include `job_id`, committed `revision`, canonical state/gate, `target_count`, `resume`, and shared transfer limit. A targeted Resume sets `resume: true`, returns actual `accepted_devices` separately from requested `target_devices`, and counts only those accepted devices; an initial dispatch counts every job target. Echoes `action`, `request_id` when provided, and the requested `target_devices` for exact response correlation, including operation errors. |
| `PUSH_JOB_ACTION_SENT` | Acknowledges `CANCEL_PUSH_JOB` or `RETRY_PUSH_DEVICES`. Fields: `job_id`, `action`. Cancel also returns `request_id` when provided, requested `target_devices`, `accepted_devices`, `rejected_devices` (device ID to reason), and `status: accepted` or `partial`. All rejected targets receive only correlated `ERROR` with `status: rejected`. Retry returns `source_job_id`, `client_request_id`, and actual `target_devices`; its `job_id` is the child job. Terminal-candidate withdrawal preserves results; unresolved cancellation waits for exact client evidence. |
| `PUSH_STATE_RESET` | A client discarded its unparseable durable Push state and started empty. Fields: `device_id`, `reason`, `detail`. The console logs it as a warning. |
| `LAUNCH_RESULT` | Forwarded result from a device |
| `DELETE_APP_RESULT` | Forwarded uninstall result from a device (adds `device_id`). A `success` is followed by a fresh `DEVICE_LIST` when the device's recorded startup app still named the removed package, since the server then drops that record. See [Remote App Uninstall](#remote-app-uninstall). |
| `REBOOT_RESULT` / `POWER_OFF_RESULT` | Forwarded power-command acknowledgement from a device. Canonical results add `device_id`; provisional results retain `connection_id` and never acquire a device ID. `accepted` = the request was received and the client is invoking the action, not proof that reboot/power-off completed; `fail` = the SDK rejected it. Results are dropped after the original provisional connection is invalidated. See [Remote Power Control](#remote-power-control). |
| `INSTALL_RESULT` | Forwarded install result from a device |
| `VERIFY_SENT` | Confirmation that verify-APK commands were dispatched. Fields: `package_name`, `sent_count`, `target_count` |
| `VERIFY_DIR_SENT` | Confirmation that verify-directory commands were dispatched. Fields: `path`, `sent_count`, `target_count` |
| `VERIFY_APK_RESULT` / `VERIFY_DIR_RESULT` | Forwarded integrity result from a device (stamped with `device_id`). The console compares it against the local reference. Exception: the `VERIFY_APK_RESULT` answering a self-update auto-verify is consumed by the server (which holds the reference) and surfaces as `SELF_UPDATE_VERIFIED` instead. |
| `SELF_UPDATE_RESULT` | Outcome of a client self-update, settled when the same device identity re-registers (or the window expires). Fields: `device_id`, `correlation_id`, `status` (`success` / `fail` / `timeout` / `untracked`), `version_code`, `target_version_code`, `detail`. `untracked` is the terminal compatibility-rollout result for an old serial that did not return; a successful GUID replacement is a separate new device. |
| `SELF_UPDATE_VERIFIED` | Outcome of the automatic post-update `EXECUTE_VERIFY_APK` the server runs against the client's own package. Fields: `device_id`, `correlation_id`, `status` (`verified` / `mismatch` / `skipped` / `error`), `detail` |
| `RETIRE_SENT` | Confirmation that `EXECUTE_SELF_UNINSTALL` commands were dispatched. Fields: `sent_count`, `target_count` |
| `RETIRE_RESULT` | Outcome of a device retire. Success is settled by *silence*: the device announced, disconnected, and stayed away for the retire window. Failure means it re-registered, reported the uninstall failed, or was still connected at the deadline. Fields: `device_id`, `correlation_id`, `status` (`success` / `fail`), `detail` |
| `GROUP_LIST` | Current `groups`, package summaries in `packages`, group-to-package `assignments`, and active `deployments`. Sent on connect, on request (`GET_GROUP_LIST`), and after group or package changes. The console warns when `registry_writable` is `false` because the registry is unreadable, or when `configuration_available` is `false` because the saved group and package settings could not be loaded. |
| `GROUP_CREATED` / `GROUP_RENAMED` / `GROUP_DELETED` | Acknowledgements for group create / rename / delete. |
| `GROUP_MEMBERS_SET` | Acknowledgement of a group's committed member list change. Fields: `name`, `members`. Scoped edits also include `operation: UPDATE_GROUP_MEMBERS` |
| `ERROR` | Error message. Fields: `message`. Rejected group creation and scoped membership edits also include `operation` and `name`. |

> **Client/server compatibility** is keyed on `major.minor`. Policy: any change
> that requires the client and server to move together (a wire-protocol or shared
> behaviour change) **must** bump the minor (or major) version; the third
> component ("build") is reserved for compatible, independent updates. This lets a
> server ship a build-only patch — e.g. `v0.2.1` server against an unchanged
> `v0.2.0` client — without the console flagging the fleet as out of sync. The
> console applies exactly this rule, comparing only `major.minor` numerically
> (`0.10` > `0.2`): a live client **behind** the server reddens that device's
> badge (it needs updating), while a client **ahead** of the server reddens the
> top-bar server version (the server is the one lagging).

> **Client update (self-update) from the console.** Next to a red (behind) badge,
> when the server holds a client APK newer than that device, the console shows an
> **Update** button. It reuses the ordinary install path (`INSTALL_APK` targeting
> the single device with the client APK's url) — the device recognises its own
> package and drives the self-update handshake (`SELF_UPDATE_STARTING` → re-register
> → verify). The server identifies its client APK by the release naming convention
> `styly-mdm-client_<version>.apk` (`.github/workflows/release.yml`); the newest one
> in `APK_DIR` wins (numeric compare; ties by mtime). That APK gets there two ways:
> an operator upload, or the **signed** client APK **bundled in the wheel** under
> `styly_mdm/client/` (package-data) and copied into `APK_DIR` on startup by
> `seed_bundled_client_apk()` — so a matching client is available out of the box. The
> bundled APK must be the signed release build: Android rejects an update signed with
> a different key. On a published release, `publish-pypi.yml`'s build job downloads the
> signed `styly-mdm-client_<tag>.apk` asset that `release.yml` uploads (polling, since
> the two run in parallel) into `styly_mdm/client/` before building the wheel, and
> fails closed if it never appears. The **wheel** carries the APK (via the `client/*`
> package-data glob); an **sdist** source build does not (setuptools-scm only packs
> git-tracked files), but `pip`/`uvx` install the wheel — so a released server ships
> with its matching client, while a from-source run relies on an operator upload.

> **Bulk client update (Update Selected).** The **Update MDM Client** command section
> extends the per-device Update button to the whole selection. It targets exactly the
> selected devices that are online *and* behind the server on `major.minor` — the same
> `canUpdateDevice` gate the per-row button uses — skipping the already-current,
> offline, and unknown-version ones. The button label carries the live count,
> **Update Selected (N)**, and is disabled when none of the selection is behind (e.g.
> the server holds no client APK on its own `major.minor`), so an operator can filter to
> *Online*, select all, and update a fleet in one click. It emits a single `INSTALL_APK`
> carrying every target device id — the same batched path `Install to Selected` uses,
> which the server throttles (`_run_install_job`) — and writes the skipped count to the
> activity log, so the gap between *selected* and *updated* is explicit. Because it
> reuses the existing `INSTALL_APK` message and install job, no new component or message
> type is introduced (the architecture / message-flow diagrams are unchanged).

> **Downloading the client APK from the console.** The same APK that drives the
> per-device **Update** button is also offered to the operator directly: when
> `CLIENT_APK_INFO` carries an `apk`, the console's top bar shows a
> **⬇ Client APK v`<version>`** link pointing at `apk.url` (i.e. the existing
> `GET /apks/{filename}` static mount — no dedicated download endpoint). It is a
> plain `<a href download>`, so it works on the non-secure `http://<LAN-IP>` origin
> the console is normally served from, and aiohttp serves APKs as
> `application/octet-stream`, so the browser saves rather than renders them. When
> `apk` is `null` (no client APK in `APK_DIR`) the link is hidden entirely. This
> means sideloading or hand-installing a client never requires reaching this
> repository's GitHub Releases page — the console alone is enough.

> **Device groups** allow at most one group per `device_id`, persisted
> server-side in `device_registry.json` under `groups`. Migration resolves
> legacy overlaps by keeping the first group by name. Selecting a group in
> the console sets the device selection to that
> group's members (devices not in the group are deselected), so commands still
> dispatch via the normal `target_devices` path (online members only). Group
> membership can include offline devices.

> **Battery telemetry** is optional for backwards compatibility. Older clients
> that never send `BATTERY_UPDATE` remain valid; their device rows simply omit
> `battery`. New clients send one update after canonical `REGISTERED` and then
> every 5 minutes while the foreground service has an acknowledged connection.
> Disconnect stops telemetry; provisional connections never send it. The server stores
> the latest battery state in `device_registry.json`, so offline devices retain
> their last-known battery percentage and charging state.

> **Transfer throttling.** An `INSTALL_APK` or a `PUSH_FILES` targeting a large group
> would otherwise make every device pull the file from the server at the same instant
> and strain LAN/server bandwidth. The streamed APK upload limit is 4 GiB.
> Push/Sync accepts up to 2 GiB of source files per job.
> The server owns a pool of **N** transfer slots
> (`MDM_MAX_CONCURRENT_TRANSFERS` env var / `--max-concurrent-transfers` flag,
> default **5**). Install, Push and Sync reserve a slot before command dispatch.
> Venue maps reserve one when the headset requests bytes and release it when the
> HTTP stream ends. A map cache hit and PICO import consume no network slot.
>
> The pool is **server-wide, not per job**. The throttle belongs to the transfer
> *resource* (the LAN, the server's uplink), not to any one action: a per-job
> semaphore would let two overlapping install jobs run 2N transfers, and would leave a
> concurrent install and push blind to each other's bytes. `transfer_slots()` builds
> the semaphore lazily on first use and never resizes it — swapping in a larger one
> would strand the coroutines already parked on the old object and briefly allow twice
> the cap.
>
> An APK transfer slot expires after `MDM_TRANSFER_TIMEOUT` (default **600 seconds**).
> A 4 GiB APK needs about 57 Mbit/s of sustained throughput per headset to finish
> within that window. A slower download may still be running when its slot is
> released. Every job-v1 Push
> download requires an assignment-scoped HTTP lease. Its transfer slot ends before
> validation or when the HTTP watchdog stops a stalled transfer; WebSocket loss
> alone does not release it. See [Push ownership](PUSH_JOBS.md#ownership-model) and
> [resumable artifact transfer](PUSH_JOBS.md#resumable-artifact-transfer) for the
> release conditions, idle deadline, and coordinated rollout requirements.
>
> `pending_transfers` is keyed by **`(device_id, task)`**, not by device: an admin can
> push files to a group that is already installing an APK, so one device may hold an
> install slot and a push slot at once. Each terminal message frees only its own task's
> slot. A disconnect still releases Install ownership.
>
> Admins see install aggregate progress via `INSTALL_PROGRESS`. The Push console
> uses full `PUSH_JOB_UPDATED` snapshots.

> **Per-device transfer state.** `INSTALL_PROGRESS` carries only aggregate counts, so
> install also broadcasts `INSTALL_DEVICE_STATE`. Job-v1 derives the
> same `Waiting…` → `Transferring…` → `Pushing…` / `Syncing…` → terminal display from
> canonical assignment states in each full job snapshot.
>
> For APK installation, state publication is ordered as follows:
>
> | State | Emitted by |
> |---|---|
> | `queued` | the job, once for the whole target list |
> | `transferring` | the dispatcher, right after `EXECUTE_INSTALL` is sent |
> | `installing` | the `DOWNLOAD_COMPLETE` **message handler** |
> | `fail` | the dispatcher (offline before its turn, failed dispatch, timeout) |
> | `success` / `fail` | the forwarded terminal `INSTALL_RESULT` |
>
> `installing` must come from the message handler rather than the dispatcher coroutine
> resuming from its released future: the coroutine's resumption would race the receive
> loop processing the client's subsequent terminal result, and if `installing` landed
> last the row would spin forever. Handling it in the receive loop makes the order
> structural, since a WebSocket preserves per-connection order.
> `release_transfer_slot()` returns whether it actually freed a live slot, so a
> `DOWNLOAD_COMPLETE` arriving after a transfer already timed out cannot resurrect
> `installing` on a device the job has written off.

> **Push files: two actions, one transport.** The console creates a job, uploads
> files to `POST /api/push-jobs/{job_id}/upload`, and dispatches with `PUSH_FILES`
> carrying the job ID. The server packages the immutable artifact and supplies
> assignment-scoped download authorization. The client verifies size and SHA-256,
> extracts safely, and waits for the required durable `beforeApply` checkpoint
> before destination mutation. Both actions use this execution path:
>
> | Console action | `delete_extras` | Semantics |
> |---|---|---|
> | **Push Files** (file or folder) | `false` | Copy and overwrite. Nothing at the destination is removed; `deleted` is always 0. |
> | **Sync Folder** (folder only) | `true` | Full mirror: extras at the destination — including now-empty directories — are deleted, so it ends up identical to the bundle (`rsync --delete` semantics). |
>
> These are two console panels rather than one panel with a delete toggle so the
> destructive operation has to be chosen **by name**. Only Sync Folder shows the
> warning and requires the "extras will be deleted" confirmation.
>
> The delete lives in exactly one place: `BundleSync.apply` in the client, gated on
> `deleteExtras`. The server derives this flag from the canonical job mode; the
> client accepts `delete_extras` only as a JSON Boolean (default false when absent)
> and rejects malformed live commands.
> There is no standalone upload/download fallback.
> `BundleSync` is deliberately Android-free so `app/src/test/.../BundleSyncTest.kt`
> can prove both branches on the host JVM (`./gradlew :app:testProdDebugUnitTest`).
>
> **Excluded from every bundle.** A folder pick drags along whatever the OS left in it —
> a `.DS_Store` per directory, an `._name` AppleDouble sidecar per file once the folder has
> been through a USB stick, `Thumbs.db`, `desktop.ini`. `PushRuntime.upload_handler`
> drops these via `is_os_metadata` before anything is written to staging, so they never
> reach the zip, never count against `MAX_BUNDLE_ENTRIES`, and never land on a device.
> Matching is case-insensitive and applies to *any* path segment, so an excluded directory
> (`.Spotlight-V100`, `__MACOSX`, `$RECYCLE.BIN`, `.Trash-1000`) takes its contents with it.
>
> The list is deliberately confined to files an OS creates on its own. `.git/`, Unity
> `.meta` files, and dotfiles at large are uploaded as-is: silently dropping content a user
> authored would be a worse failure than shipping an unwanted `.DS_Store`. An upload that is
> *entirely* metadata is rejected with 400 rather than producing an empty bundle — a Sync
> Folder given an empty bundle would wipe the destination. Since the console's pre-upload
> file count comes from the browser and the post-upload count comes from the server, the
> upload response returns `skipped_count` and the console logs what was excluded rather than
> letting the two numbers silently disagree.
>
> Because a mirror deletes, and because the PICO ToBService exposes **no privileged
> file-copy API**, two constraints apply to both actions and are enforced on the
> server (syntactic) and the client (canonical): the destination must live under
> **shared/primary external storage** (`/sdcard` · `/storage/emulated/0`) — the
> client can only reach shared storage with `java.io.File` I/O, so app-scoped
> `Android/data/<pkg>/` directories are *not* targetable — and it must be neither
> the storage root nor a protected top-level directory (`Android`, `Download(s)`,
> `DCIM`, `Pictures`, `Movies`, `Music`, `Documents`, `Alarms`, `Notifications`,
> `Podcasts`, `Ringtones`) so a mistyped path cannot wipe unrelated user/media data.
>
> Both actions reuse the per-device PROGRESS column, showing `Waiting…` →
> `Transferring…` → `Validating…` → `Pushing…` / `Syncing…` → `✓ pushed` / `✓ synced`
> (with the `+added ~updated -deleted` summary) / `✗ failed`. `Validating…` covers
> SHA-256 verification, ZIP validation, and extraction; it has no percentage progress.
> Download SHA-256 normally covers received buffers after successful writes, rather
> than rereading stored bytes. A Resume in a new execution rehashes the complete
> downloaded file during validation; hashing state is not persisted across executions.
> The current console derives these
> states and the Push/Sync verb from each canonical `PUSH_JOBS_SNAPSHOT` /
> `PUSH_JOB_UPDATED` assignment. The initial snapshot is a full replacement, so a
> reconnect also removes jobs outside the server's retention window instead of leaving
> stale rows. The column still holds one state per device: a later install or verify
> replaces the Push/Sync cell, and older job snapshots cannot reclaim that non-push
> state. The bridge stores its owned state in `deviceTaskState[id]` and `taskCellHtml()`
> repaints it after `DEVICE_LIST` renders; the log keeps the retained canonical jobs.

## Integrity Verification

On-demand check that a package (or a directory) on a managed device matches a
reference the operator holds locally. The **reference is computed client-side**
(in the browser, or with the `styly-mdm hash` CLI) and the **comparison happens
client-side**; the server only relays the `VERIFY_*` messages (it never hashes).
This keeps two hard constraints: a 1 GB+ APK is **never uploaded** just to be
checked, and no HTTPS/secure-context is required — the browser hashing is pure JS
(`crypto.subtle` is unavailable over plain `http://<LAN-IP>`).

Verdicts appear in the same per-device **PROGRESS column** as install and push
(`⟳ Verifying…` → `✓ match` / `✗ mismatch` / `✗ not found` / `✗ error`), so the mismatching
headset is identified in the device row rather than in a separate list. The column is too
narrow for `missing 3 · added 0 · changed 1`, so that detail is carried in the cell's
`title` tooltip and written to the log, which keeps every verdict even after a later job
overwrites the cell.

The reference, browser, and device implementations must agree byte-for-byte, so
the algorithms below are a fixed spec (the canonical Python implementation is
`mdm-server/styly_mdm/integrity.py`).

**APK (`VERIFY_APK`) — `size` + Central-Directory digest.** An APK is a ZIP; its
tail holds the Central Directory (every entry's CRC-32 + sizes). `cd_sha256` is the
SHA-256 of `file[CD_offset .. EOF]`, where `CD_offset` is the little-endian uint32 at
offset 16 of the End-Of-Central-Directory record (the last `PK\x05\x06` whose
`position + 22 + comment_length == file_length`). This covers every entry while
reading only a few hundred KB regardless of APK size. A device match requires
`found && size == reference.size && cd_sha256 == reference.cd_sha256`. The device also
returns `full_sha256` (whole-file, hardware-accelerated), `version_code`,
`version_name`, and `signer_sha256` (SHA-256 of the current signing certificate) as
diagnostics shown on a mismatch. ZIP64 archives (CD offset sentinel `0xFFFFFFFF`) are
not supported and return a clear error rather than a wrong range.

Picking a reference APK also **auto-fills the package name** to verify. The console
reads `AndroidManifest.xml` out of the picked file (Central Directory → Local File
Header → stored as-is or inflated with `DecompressionStream('deflate-raw')`, which,
unlike `crypto.subtle`, works on a non-secure origin) and parses the binary AXML for
the `<manifest>` element's `package` and `versionName`. Both storage forms occur in
practice: Unity release APKs store the manifest, Gradle debug APKs deflate it, and the
AXML string pool may be UTF-8 or UTF-16. This is a progressive enhancement — on any
parse failure the console logs a warning and the field falls back to manual entry.
A name the operator typed is never overwritten by a failed parse, but one the console
filled in from a *previous* APK is cleared, so a reference can never be verified
against a stale package name.

*Known limitation (accepted):* `size` + CD digest does not detect in-place data
corruption that preserves the stored CRC-32 (ZIP CRCs are build-time constants). This
is rare — Android verifies the APK signature at install. `full_sha256` is already
returned for a future byte-exact "strict" mode. Phase 1 targets the single `base.apk`
(`sourceDir`); split-APK combination is a possible future extension.

**Directory (`VERIFY_DIR`) — manifest + tree hash.** For each regular file the device
records `{relative_path, size, sha256}` (paths forward-slashed, relative to the target
directory), sorts entries by the **UTF-8 byte order** of `relative_path`, and hashes
`relative_path + "\n" + size + "\n" + sha256 + "\n"` per entry into a single `tree_hash`.
The console compares `tree_hash` for same/different and, when both manifests are present,
diffs them to list missing / added / changed files. Policy: empty directories are not
represented, and an unreadable file makes the whole result an error. The device and the
`styly-mdm hash` CLI also exclude symlinks without following them; the browser cannot —
neither `webkitdirectory` nor the Entries API exposes whether an entry is a link — so a
reference folder containing symlinks will hash their contents and mismatch a device that
skipped them. Directory checks are
bounded to **shared external storage** (`/sdcard`), which is what `MANAGE_EXTERNAL_STORAGE`
grants; the device canonicalizes the path and refuses anything outside that root. Large
trees can omit the per-file `manifest` (a cap on entry count) and still compare by
`tree_hash`.

**OS metadata is not content.** `integrity.is_os_metadata()` — mirrored as `isOsMetadata()`
in the console — matches `.DS_Store`, `Thumbs.db`, `desktop.ini`, AppleDouble `._*` sidecars,
`__MACOSX/`, `.Spotlight-V100/` and friends on *any* path segment, case-insensitively. It is
applied in exactly two places, and they are the same place conceptually: `POST /api/push-jobs/{job_id}/upload`
drops these files on the way into a push bundle, so a device never receives them; and the
**reference builders** (browser and `styly-mdm hash`) drop them too, so a reference describes
what push actually delivers. Without the second half a macOS reference folder reports a
permanent `missing N` — reference-only files land in **`missing`**, not `added` — against a
device that is byte-identical. The list is deliberately narrow: `.git/`, Unity `.meta` and
dotfiles at large are content, and silently dropping content is worse than keeping a stray
`.DS_Store`. The count is reported (`excluded_count`, shown in the console) rather than hidden.

The **device does not apply this filter** — it reports what is actually on disk, and needs no
client release to stay correct. So the invariant is not "all three implementations hash any
input identically"; it is: *the reference builders agree with each other and model what push
delivers, while the device reports ground truth.*

Content can reach a device by routes other than push — copied over USB/MTP from a Mac, say —
and then the device really does hold `.DS_Store` files. `classifyDir()` therefore re-folds the
device's manifest with the OS-metadata entries removed before it declares a mismatch, and
reports `N OS metadata ignored on device`. The device sends its manifest already sorted by
UTF-8 byte order, and removing entries preserves that order, so the re-fold is exact. Genuine
differences still surface: a missing or changed content file is reported as before. Above the
device's manifest entry cap no manifest is sent, so OS metadata cannot be discounted — the
console says `too large for a per-file diff` rather than blaming the operator's tree.

**Generating a reference.** In the console, pick a local `.apk` (Verify APK) or supply a
folder (Verify Directory) — it is hashed in the browser, never uploaded.

A reference folder can be **dropped onto the Verify Directory drop zone** or chosen with
*Choose Folder*. Both produce the same manifest, but the drop zone exists because Chrome
shows a *"Upload N files to this site?"* confirmation for any `<input webkitdirectory>`
pick — alarming, and untrue here. A drop instead arrives via `DataTransferItem.webkitGetAsEntry()`,
which raises no such prompt and, unlike `showDirectoryPicker()`, works on the non-secure
`http://<LAN-IP>` origin the console is served from. Two traps make the drop path subtly
wrong if reimplemented: `DirectoryReader.readEntries()` returns the directory in batches
(100 at a time in Chrome) and must be pumped until it yields an empty array, or the
manifest is silently truncated into a false mismatch; and `webkitGetAsEntry()` must be
called before the handler's first `await`, because `DataTransferItem`s are emptied as soon
as it yields. Because the Entries API cannot identify symlinks, the walk is bounded by a
depth cap instead of the device's symlink skip.

For large trees the `styly-mdm hash <path>` CLI is faster and deterministic — the console's
pure-JS SHA-256 runs around 80 MB/s, since `crypto.subtle` is unavailable on a non-secure
origin. It prints the same JSON the console consumes and runs on the machine that holds the
tree (which may differ from the server host):

```bash
styly-mdm hash ./content            # directory -> {tree_hash, file_count, total_size, excluded_count, manifest}
styly-mdm hash ./app-release.apk    # APK       -> {size, cd_sha256}
```

## Client Self-Update

Installing an APK whose package is `com.styly.mdmclient` makes the client replace *itself*.
Android kills the process during package replacement, so the `IIntCallback` that normally
reports the install result dies with the binder: on success it never fires and the WebSocket
simply drops. The #39 device spike measured what happens next on PICO (A9210 / PUI 5.15.5 /
Android 14): **nothing restarts the client** — `pbsAppKeepAlive` does not survive the
replacement and `MY_PACKAGE_REPLACED` is never delivered, even to an enabled receiver of a
non-stopped package. A device reboot recovers fully unattended (`BootReceiver` gets both
`com.pvr.tobservice.SERVICE_AUTO_BOOT` and `BOOT_COMPLETED`), but the scheduled power
cycle failed on the tested A9210 running PUI 5.15.5. The date-based, five-argument
startup and shutdown calls returned `-1` because the firmware's SELinux policy denies the poweroffalarm
app access to the Qualcomm RTC alarm HAL (`avc: denied { find }` for
`vendor.qti.hardware.alarm.IAlarm`, `permissive=0`) — a platform decision no app code can
change. (Also measured: the timing APIs resolve `com.google.gson.JsonObject` internally,
and tobservicelib's AAR declares no dependencies, so without an explicit Gson dependency
they kill the process with a `NoClassDefFoundError` that no `catch (Exception)` sees —
which is why the SDK-facing guards catch `Throwable`.)

Recovery therefore comes from the **guard app** (`guard/`, `com.styly.mdmguard`): a
separate package the client's self-replace cannot kill. `GuardService` binds TobService,
registers its own keep-alive, and every 10 s checks the client's process
(`getRunningAppProcesses`); when the client is down (and its package still installed — a
deliberate uninstall is not fought), it starts it back up with TobService's privileged
`startForegroundService`, which is exempt from background-start restrictions and punches
through the stopped state (verified on device: revival lands in seconds, even after
`am force-stop`). The watch is mutual — the client *provisions* the guard: the guard APK
ships embedded in the client build (`assets/guard.apk`, packed by `:app`'s
`copyGuardApk*` tasks from `:guard`), and `MdmClientService`'s 60 s tick silent-installs
it whenever it is missing or older than the embedded copy (journalling
`GUARD_INSTALLED`), then starts it when it is installed but not running (journalling
`GUARD_STARTED` on the transition). Deploying the client therefore deploys the guard, a
directly-deleted guard comes back within a tick, and guard upgrades ride client updates
(the replaced guard's process dies and the next tick restarts the new build). The
guard's lifecycle is coupled to the client's: it has no launcher entry (no activity at
all), so when the client's package goes *missing* — a true uninstall; a replace never
reads as missing — the guard stands down and, once 10 minutes of absence accumulate,
silently uninstalls itself through TobService rather than squatting invisibly on the
device (verified on device, including that TobService accepts an uninstall of the
calling package). Two mechanisms make that survive the guard's own death: the absence
clock is persisted wall-clock time (a restarted process resumes it instead of starting
over — verified by crashing the guard mid-grace), and a self-chaining deadman alarm
(`setAndAllowWhileIdle` + WAKEUP → `DeadmanReceiver`, hourly) restarts the service
through process death and device sleep — needed because the watchdog's Handler ticks
only run while the process is alive and the device is awake, and after the client's
uninstall nothing else can bring the guard up to finish the job. Uninstalling the
guard removes its alarms with it. The power-cycle timers are kept only as the fallback for devices
whose firmware allows them.

The self-update flow:

1. **Hash gate.** `EXECUTE_INSTALL` carries `full_sha256`/`cd_sha256` of the file the
   server is dispatching (computed once per job from the upload in `apks/`). After the
   download, the client compares `full_sha256` (`InstallPolicy.hashGateError`) and refuses
   on mismatch. A *self*-update is refused outright when the server sent no hashes — a bad
   client build costs remote control of the device and Android offers no rollback.
2. **Arm recovery.** The client confirms the guard is running before relying on it:
   `GuardLink.ensureRunning` checks the guard's process, starts it if needed, and polls up
   to 5 s for it to appear. With the guard confirmed, the update proceeds with
   `recovery=guard`. Otherwise the client falls back to the power-cycle timers.
   On PICO 4 Ultra Enterprise, `PowerCycleTimers.arm` first checks that the
   device's recurring shutdown timer is available. An enabled recurring schedule
   or unreadable status returns `REFUSED_SHUTDOWN_SCHEDULE` before either timer is
   changed. If available, `arm` schedules a one-shot shutdown at now+2 min and startup at
   now+3 min via the PICO timing APIs (`IToBServiceProxy.openTimingShutdown` /
   `openTimingStartup`, absolute `(year, month-1-based, day, hour, minute)`; computed by
   `PowerCycleSchedule`, which is unit-tested for the 0- vs 1-based month and date
   rollovers). If that also fails, the self-update is refused — installing with no way
   back would strand the device. The armed state is persisted so the replacement build
   knows to disarm. A *partial* arming failure (a shutdown timer that opened while its
   paired startup did not) is the dangerous case: it would power the device off with no
   scheduled return, and the disarm retry only runs at the next process start, which a
   powered-off device never reaches. So `arm` does not simply return on a partial failure —
   it closes both timers in-process with a bounded retry (`resolvePartialArm`,
   unit-tested), and only reports the refusal as *safe* once the shutdown timer is
   confirmed closed. If it cannot be, `arm` returns `REFUSED_UNSAFE` and the client sends
   an `INSTALL_RESULT` fail whose detail flags the unsafe state, so a reachable device
   surfaces it to the console rather than silently treating the refused install as enough
   recovery. (No client code can force an unresponsive timing API to close, so a
   persistent failure is surfaced, not eliminated.)
3. **Announce, then install.** The client persists the update marker (target
   `versionCode` + correlation id), sends `SELF_UPDATE_STARTING`, waits for the outbound
   queue to flush (OkHttp `send()` only enqueues), and invokes the silent installer. The
   process dies; the install commits ~30 s later.
4. **Server-side `updating`.** The server records the pending update; the disconnect
   renders the device as `updating` (not `offline`) in `DEVICE_LIST`, and the install cell
   shows `Updating…` via `INSTALL_DEVICE_STATE`. If a canonical identity does not
   re-register within `MDM_SELF_UPDATE_TIMEOUT` (default 480 s), the update is reported
   as `timeout`. A legacy serial that does not return is instead reported as `untracked`,
   because a successful replacement registers under an unrelated provider GUID.
5. **Revival.** The guard's next watchdog tick finds the client down and starts the new
   build through TobService (measured on device: down for ~3 s, `SELF_UPDATE_VERIFIED`
   ~4 s after dispatch). The new build confirms the update marker and — on that
   confirmed landing, independent of which recovery mechanism brought it back — sweeps
   the downloaded APK from `Downloads/styly-mdm/` (`MdmClientApplication.onCreate`; the
   dead process could never delete it), reconnects, and re-registers with its
   `version_code`; its journal records the start with `reason=guard`. On the power-cycle fallback the reboot does the same
   through the boot path, and the new build additionally disarms the timers: disarm is
   treated as done only when both `closeTiming*` calls confirm success — neither throwing
   nor returning a non-zero code (they are `int`-returning APIs). Any unconfirmed close
   keeps the persisted armed flag set so the next process start retries, rather than
   retiring a shutdown timer that may still be live; after `MAX_DISARM_ATTEMPTS` (3)
   starts the flag is retired anyway, so a past-due one-shot timer that can no longer be
   closed does not loop the recovery on every boot (`POWER_CYCLE_CLOSED` records
   `cleared` / `retry_pending` / `gave_up`).
6. **Result + auto-verify.** When the same identity returns, the server settles the update
   by comparing the re-registered `version_code` against the target
   (`SELF_UPDATE_RESULT`, carrying the correlation id), then runs `EXECUTE_VERIFY_APK`
   against the client's own package and compares the
   reported hash with its reference, broadcasting `SELF_UPDATE_VERIFIED`. The reference is
   pinned to the hashes captured when `EXECUTE_INSTALL` was dispatched to that device
   (`last_install_dispatch`), not a re-hash of the client-echoed filename, so a same-name
   re-upload — or a wrong/empty echo — between dispatch and announcement cannot shift the
   verify reference off the bytes the device actually installed. That answering
   `VERIFY_APK_RESULT` is consumed server-side, never forwarded — the console would
   otherwise classify it against a browser-local reference that does not exist. The
   re-registered device is online and responsive, so this wait is bounded by
   `MDM_SELF_UPDATE_VERIFY_TIMEOUT` (default 120 s): a client that never answers is
   reported as a verify `error` rather than pinning the entry in the `verifying` phase.

On **install failure** the process survives and the `IIntCallback` fires: the client
sends the usual `INSTALL_RESULT` fail, which also clears the server's pending state, and —
when the power-cycle fallback armed timers — disarms them. Because the callback firing at
all proves the process was *not* replaced, the disarm ignores the result code; it is gated
on the persisted armed flag, so the guard path (which opens no timers) skips it. The guard
also doubles as the "install invoked, nothing happened" recovery: whichever build ends up
installed, a dead client is started back up within one watchdog tick.

### Deployment invariants

- **Deploy the server before pushing a new client.** A client refuses to self-update
  without server-supplied hashes, so an old server cannot push the new client onto devices.
- **The guard needs no deployment of its own.** It ships inside the client APK and the
  client's tick installs/starts/upgrades it (a release client embeds the release-signed
  guard — `:guard` uses the same env-driven signing as `:app`, so `assembleProdRelease`
  covers both). A freshly installed guard is in the stopped state and receives no boot
  broadcast until a reboot; the tick starts it within a minute, and from then on boot
  (`BootReceiver`), keep-alive, and the mutual watch keep it up. Uninstalling the client
  releases its guard via the self-destruct grace — no separate cleanup step. Without a
  running guard, a self-update falls back to the power-cycle timers and — on firmware
  where those are refused — the update itself is refused with an `INSTALL_RESULT` fail
  naming both.
- **The first rollout is manual.** Clients older than this feature (≤ v6) have no recovery
  path: self-updating them still strands the device until a manual reboot. The same holds
  for any client whose *running* build predates a fix in this area — the running build is
  the one that executes the update, so a broken self-update path cannot be fixed *by* a
  self-update. Plan one cable/attended update per device to cross onto the new client.
- **Only local uploads are verified.** An `apk_url` outside the server's `apks/` directory
  yields no hashes: normal installs proceed unverified (as before), self-updates refuse.
- **A server restart mid-update loses only the reporting.** The pending state is in-memory;
  the device still recovers on its own (the power cycle is device-side) and re-registers as
  a normal client. The `updating` label and the `SELF_UPDATE_RESULT` are the only casualties.
- **The compatibility cutover does not correlate identities.** If an old serial client
  returns unchanged, its version comparison reports failure and it remains targetable for
  retry. If the new build succeeds, its provider GUID is persisted as a completely new
  device with no inherited label, groups, Push history, or update result. Locally retained startup-app settings are reported again during registration. The
  old serial row is removed only by an explicit Forget action.

### The update journal

`UpdateJournal` is a persistent event log in `stylymdm_prefs`, and the only post-mortem that
survives the process being killed. It is written with `commit()` rather than `apply()`,
because `apply()`'s background writer thread does not survive package replacement.
`MdmClientService.installApk` records the target `versionCode` and a correlation id *before*
invoking the silent installer, so the replacement process can tell "I was updated" apart from
"I crashed and restarted".

The journal is readable in the headset under **Settings → Update Journal**, so diagnosing a
failed update does not require adb. Serialization lives in `UpdateJournalCodec` (one
tab-separated event per line) and is unit-tested on the host JVM. The events around a
self-update: `INSTALL_REFUSED` (hash gate), `SELF_INSTALL_INVOKED` (whose detail carries
`recovery=guard|power_cycle`), then — in the replacement process — `APP_ONCREATE`,
`SELF_UPDATE_CONFIRMED`, and `SERVICE_START_COMMAND reason=guard` when the guard did the
revival. On the power-cycle path, `POWER_CYCLE_SCHEDULED` (with the PICO timing API
read-back strings) precedes the install and `POWER_CYCLE_CLOSED reason=recovery` follows
the reboot; `POWER_CYCLE_CLOSED reason=install_failed|schedule_failed` mark its failure
paths. `GUARD_STARTED` and `GUARD_INSTALLED` record the client's half of the mutual
watch: the tick started a guard that was installed but down, or silent-installed the
embedded guard because it was missing or older (with a `failed result=` entry when that
install reports an error; both are gated to once per absence episode).

When testing, note that a debug-signed APK cannot replace a release-signed install (silent
install fails with `106 Package conflict`), that the `prod` and `dev` flavors share
`applicationId` and therefore replace each other, and that `versionCode` must strictly
increase (`-PversionCodeOverride`).

## Device Retirement

At final venue handover the MDM client must not remain on delivered devices (issue #49):
an orphaned client still probes for a server on every network transition (and, before the
bounded connection window, reconnect-looped indefinitely), and an unmanaged
remote-control agent should not ship with delivered hardware. The console's **Retire Devices** command makes selected clients uninstall
themselves — the same `pbsControlAPPManger(PACKAGE_SILENCE_UNINSTALL, <own package>)`
primitive the guard's self-destruct uses (device-verified there, including that TobService
accepts an uninstall of the calling package).

The flow inverts the self-update's success signal: a removed client can send nothing, so
**silence is success**.

1. The console (checkbox gate + a native confirm — the operation is remotely
   irreversible; recovery means physical USB access per unit) sends `RETIRE_DEVICE`.
   The server fans out `EXECUTE_SELF_UNINSTALL` to each online target with a fresh
   server-generated `correlation_id` and acks with `RETIRE_SENT`. Offline devices cannot
   be retired — the uninstall has to run on the device.
2. The client, on `EXECUTE_SELF_UNINSTALL` (all on a dedicated thread, journalled as
   `RETIRE_STARTED` / `RETIRE_GUARD_UNINSTALL` / `RETIRE_FAILED`):
   1. sets `retireInProgress`, which pauses the mutual-watch tick so the guard is not
      re-provisioned mid-teardown;
   2. **uninstalls the guard first** (bounded 15 s wait, then proceeds regardless).
      Left to its own self-destruct the guard would linger up to ~10 min — or up to
      ~1 h if its process is down, until the deadman alarm — and could fire one futile
      revive into the kill window. If this step fails, the passive self-destruct still
      cleans it up;
   3. best-effort deregisters the ToBService keep-alive so nothing tries to resurrect
      a removed package;
   4. sends `SELF_UNINSTALL_STARTING` (echoing the correlation id) and flushes the
      socket, then invokes the self-uninstall. No recovery is armed and nothing is
      persisted: after a successful retire nothing is supposed to come back.
3. The server parks the announcement in `pending_retires` and starts the retire window
   (`MDM_RETIRE_TIMEOUT`, default **120 s**). The coming disconnect renders the row as
   `retiring`. Both failure modes surface well inside the window: a client whose
   uninstall never ran still holds its WebSocket (checked directly at the deadline), and
   a merely-killed client is restarted by the keep-alive and re-registers within the
   fresh connection window its process restart opens (seconds) — no reboot is involved,
   which is why this window is much shorter than `SELF_UPDATE_TIMEOUT`.
4. Terminal states, reported as `RETIRE_RESULT`:
   * **Success** — the device stayed away for the whole window. The registry record is
     flagged `retired` (persisted in `device_registry.json`), the row turns to the
     terminal greyed `retired` state, and the existing forget button removes it when
     the operator is done. Retired devices are structurally excluded from command
     targets (they are never online).
   * **Fail** — the device re-registered within the window, sent a
     `SELF_UNINSTALL_RESULT` failure (e.g. ToBService refused the uninstall), or was
     still connected at the deadline. On the client, a failed retire clears
     `retireInProgress` so the next mutual-watch tick reinstalls the guard the retire
     already removed — a failed retire never leaves the device unguarded.

A retire announced while a self-update is pending supersedes it (the stale entry and its
timeout are dropped). A device that is later reinstalled by hand and re-registers is
re-adopted: registration rewrites the registry record, deliberately dropping the
`retired` flag. `pending_retires` is in-memory on purpose: a server restart mid-window
loses the entry, so a device can never be marked retired spuriously — it simply shows
`offline` and the operator re-checks it and uses Forget.

What remains on the device after a retire: pushed content and the
`Download/styly-mdm/` staging directory. **The console's Startup App feature does not
survive a retire**: it is client state (the package name lives in the client's
SharedPreferences and the launch happens when the client's own service starts), so once
the client is gone nothing auto-launches the delivered content. A handover that needs
boot-time auto-launch must configure the device's kiosk/boot app by other means before
retiring. First-fleet verification checklist (once per firmware, on one unit): that the
client and guard packages are both gone after the retire, and that no ToBService
keep-alive or appops residue misbehaves (`MANAGE_EXTERNAL_STORAGE` pointing at a removed
package is inert but worth a glance).

## Remote Power Control

An operator can reboot or power off selected devices from the console's **Power Control**
section (`REBOOT_DEVICE` / `POWER_OFF_DEVICE` → `EXECUTE_REBOOT` / `EXECUTE_POWER_OFF`,
fanned out to online targets exactly like `LAUNCH_APP`, un-throttled since the message
carries no transfer). On the device this is the PICO advanced device-control API,
`IToBService.pbsControlSetDeviceAction(DEVICE_CONTROL_REBOOT | DEVICE_CONTROL_SHUTDOWN,
…)` — reachable on the same TobService binder the silent-install path already uses and
gated by the `pico_advance_interface` manifest flag the client already declares. No new
permission and no SDK addition were needed; shipping the two command handlers is what
requires a client update + redeploy.

**Need attention is a separate power-only target class.** A provisional socket is not
registered as a device and is never written to the device registry or group state. The
server issues a random `connection_id` for the live socket, preserves it across status
updates on that socket, and invalidates it on disconnect or canonical promotion.
Status updates preserve an already acknowledged connection's readiness; the first
registration remains ineligible until its acknowledgement is sent. The
console maintains Need attention selection separately from normal-device selection;
entering or leaving Need attention clears both selections and the shared power
confirmation checkbox. Switching between Groups and Devices preserves selection. The
Need attention tab enables only Reboot and Power off for entries advertising
`provisional_power_control_v1`; older clients show **Client update required** and cannot
be selected. The confirmation dialog includes the model, IP, and shortened connection
ID.

Need attention requests use only `target_connections`. The server validates a non-empty
list of unique, non-wildcard connection IDs, rejects a simultaneous `target_devices`,
and resolves each target through a dedicated provisional branch. An empty or stale
connection list is an error and never means all devices. The server checks the live
connection, readiness, capability, and connection ID again immediately before the
WebSocket send; the final WebSocket guard permits only `EXECUTE_REBOOT` and
`EXECUTE_POWER_OFF` on that provisional socket. Any other admin command carrying
`target_connections` is rejected before normal target resolution, including Push/Sync.

The Android client accepts those two commands only after `REGISTERED_PROVISIONAL`,
reuses `executePowerControl()`, and sends the accepted/fail result through the same
socket and connection ID. A result from a replaced, disconnected, or promoted socket
is dropped. The client gives the result up to two seconds to drain before the PICO API
call. A flush timeout does not cancel the action while the command connection remains
active. `accepted` is not proof of delivery, a reboot, power-off, or identity recovery.

**Power off while charging.** The shutdown path invokes
`DEVICE_CONTROL_SHUTDOWN` without changing the PICO device-wide *"power off with USB cable"*
setting. This prevents a remote power-off from modifying a persistent system setting. On tested
PICO devices, whether a cabled headset can power off depends on the current PICO setting and
device firmware; behavior may vary by model and PUI version. If the device remains online,
check that setting. If the SDK rejects the shutdown, the client reports `POWER_OFF_RESULT: fail`.
Reboot does not touch this setting.

For both canonical and provisional power commands, the client cancels execution if
its original command connection is invalidated before the power call. Results never
use a replacement socket. A flush timeout alone does not cancel an active command.

**Outcome model — the success signal is the device going offline, not a RESULT.** A
successful reboot/shutdown tears down the client process and the WebSocket before any
`*_RESULT: success` could flush, so the client instead sends `REBOOT_RESULT` /
`POWER_OFF_RESULT` with `status: accepted` **before** invoking the SDK call (flushing it
with a best-effort wait on a worker thread via `awaitOutboundFlushForCommand`), and only ever sends
`status: fail` when the SDK *rejects* the call — in which case the device stays up and the
frame reaches the server. The real confirmation is therefore the row dropping **offline**
(and, for a reboot, reconnecting after ~30–60s), read from the connection status. The
console logs `accepted` as "watch for it to go offline" and never waits for a success
frame that cannot come.

Both actions are disruptive (a powered-off headset **cannot be turned back on remotely** —
it must be woken physically), so the console gates the two buttons behind one shared
confirmation checkbox plus a per-action `confirm()` dialog naming the targets, mirroring the
Retire pattern. Offline devices are filtered out of the target set before dispatch (the
SDK call has to run on the device).

## Remote App Uninstall

An operator can remove a pushed content app from selected devices in the console's
**Uninstall App** section (`DELETE_APP` → `EXECUTE_UNINSTALL` → `DELETE_APP_RESULT`,
issue #63). Without it the only way to remove an app was physical access per unit
(`adb uninstall`) — the per-device handling MDM exists to avoid. The fan-out is the
`LAUNCH_APP` shape (online targets only, un-throttled: nothing is transferred), and on
the device it is the same silent-package API the install and retire paths already use,
`pbsControlAPPManger(PACKAGE_SILENCE_UNINSTALL, package_name, …)`, on the TobService
binder gated by the `pico_advance_interface` manifest flag the client already declares.
The operator supplies the package name; there is no installed-app inventory to pick from
yet.

**Outcome model — a normal, always-arriving result.** This is *not* the retire flow.
Retire's "silence is success" machinery exists only because a self-uninstall kills the
process before the `IIntCallback` can matter; uninstalling somebody else's package leaves
the client alive, so the callback always fires and `DELETE_APP_RESULT` reports success or
failure directly, like `INSTALL_RESULT`. A package that is not installed is caught before
the SDK call and reported as a plain `Package not installed` failure rather than a raw
PICO result code.

Every attempt still carries its own token, and exactly one terminal `DELETE_APP_RESULT`
is sent per `EXECUTE_UNINSTALL`. A callback that never arrives is bounded by a wait, and
the package list — not a guess — decides the outcome at that point: gone means the
uninstall did happen. A callback that arrives *after* that wait is dropped rather than
allowed to touch state, since a retry may already own the package by then; and a
duplicate command for a package already in flight is answered with an immediate
failure rather than silence, because the server acked its dispatch with
`DELETE_APP_SENT` and the operator is owed an outcome for it.

**STYLY-MDM's own packages are refused**, on the server (`PROTECTED_PACKAGES`) *and*
again on the client (checked against its own package name and `GuardLink.GUARD_PACKAGE`,
so a drift between the two lists degrades to a device-side refusal). Uninstalling the
client here would skip the entire ordered retire ceremony — guard first, keep-alive
deregistration, the `SELF_UNINSTALL_STARTING` announcement, recovery on failure — and
leave a device unmanaged with no console-side way back. [Device Retirement](#device-retirement)
is the only sanctioned path.

**Startup App interaction.** An uninstalled package must not stay the device's startup
app, or every boot would launch something that no longer exists. The client therefore
clears the startup-app setting *before* the uninstall and reports `startup_app_cleared`;
the server then drops its own record and re-broadcasts `DEVICE_LIST`. If the uninstall
fails, the client puts the setting back, so a failed operation changes nothing.

Both sides scope that to *the package being removed*, never to "whatever is set now" —
an operator can point the device at a new startup app while the uninstall is still
running, and that newer setting must survive. The server clears only a record that
still names the uninstalled package (`SET_STARTUP_APP` is recorded at dispatch, so a
late result would otherwise wipe the new one); the client restores only when nothing
else has set a startup app since.

The action is irreversible from the console — the app's data goes with it and the APK has
to be pushed again — so the console gates it behind a confirmation checkbox plus a
`confirm()` dialog naming the package and the target devices, mirroring the Retire and
Power Control pattern.

## Client Connection Lifecycle (bounded connection window)

At an installed venue the mdm-server is not necessarily running all the time — it may
be brought up only when devices need to be managed. The client therefore never retries
forever (issue #67 — every retry wakes the Wi-Fi radio out of power-save and every
discovery broadcast lands on the venue network). Instead, connection attempts are only allowed
inside a **connection window**, driven by a plain-Kotlin state machine
(`ConnectionScheduler`: `IDLE` / `WINDOW_OPEN` / `CONNECTED` / `SILENT`, host-JVM
tested) that `WebSocketManager` executes on the main looper:

1. **The window opens on a network-available transition**, not on boot: the client
   registers a `ConnectivityManager` default-network callback, which also fires
   immediately when a network is already up — so a process restart (self-update,
   settings save, reboot) gets a fresh window too. A fresh window likewise opens when
   an **established connection drops** while the network is still up.
2. **Inside the window**, the connection target is fixed when the window opens. Manual
   mode retries only the URL saved in Settings; it never runs UDP discovery or falls
   back to the discovery cache/default URL. Auto-Discovery mode starts every attempt
   with UDP discovery and connects to the discovered URL, or falls back to the last
   discovery cache/default when nobody answers. Manual configuration and the discovery
   cache use separate preference keys, so discovery never overwrites the operator's
   URL. Failed attempts retry on a fixed interval; OkHttp's `connectTimeout` is
   shortened to 3 s so a single black-holed attempt cannot consume the window.
3. **On expiry without a connection** the in-flight socket is aborted (`cancel()`, no
   close handshake) and the client goes fully **silent** — no WebSocket attempts, no
   UDP, no pings — showing `Standby (no server found)` in the notification and
   Settings screen. Losing the network cancels everything the same way (`IDLE`).
4. **Recovery from silence** is any new network-available transition: toggling Wi-Fi,
   rebooting while the server is up, or restarting the client process.

Older clients stored both Settings input and discovery results under `server_url`, so
their origin cannot be recovered during upgrade. That legacy value is treated as a
discovery cache. Operators who need it pinned as a manual endpoint must re-enter it in
Settings and tap **Save & Connect**. **Use Auto-Discovery** removes both the manual
preference and the previous discovery cache, then restarts the service so a fresh discovery
begins immediately. A successful discovery creates a new cache for later fallback.

The manual Settings field accepts an IPv4 address or hostname with an explicit
port, for example `192.168.1.100:7070` or `mdm.local:7070`. The client expands it
to `ws://<address>:<port>/ws/device`; inputs containing a scheme or path are
rejected. After a successful connection, the Settings screen and foreground
notification show the target as `Connected (<address>:<port>)`.

### Connection tunables (`/sdcard/styly-mdm/config.json`)

The window duration and retry interval have built-in defaults and can be overridden by
an optional JSON file on shared storage — placed by an operator (file manager / `adb
push`) or delivered to a connected fleet via `EXECUTE_PUSH_FILES` (the path is outside
the protected top-level media dirs precisely so a push bundle may write it):

```json
{ "connect_window_seconds": 10, "connect_retry_interval_seconds": 2 }
```

| Key | Default | Meaning |
|---|---|---|
| `connect_window_seconds` | 10 | How long after a network-available transition (or a connection drop) the client keeps trying before going silent |
| `connect_retry_interval_seconds` | 2 | Delay between attempt cycles inside the window |

Each key falls back to its default independently when missing or invalid
(non-numeric/non-positive); fractional seconds are accepted. The file is re-read every
time a window opens, so a pushed config takes effect on the next network transition or
disconnect — no reinstall or reboot. A device that has never reached a server can only
run on the defaults (the push channel needs a live socket).

### Duplicate connections: the newer WebSocket owns the device

A reboot does not always close the client's socket cleanly — the server can still hold
the pre-reboot WebSocket open (it only notices at the next 30 s heartbeat) when the
rebooted client has already reconnected and re-registered. Two live connections then
carry the same `device_id`. The server orders sockets when their WebSocket handlers
start (issue #120).

Every `REGISTER` that claims or refreshes a device enters through one per-device
**registration gate** (`_DeviceRegistrationGate.admit`). The gate covers a first
registration, a provisional promotion and a refresh. It admits one registration at
a time and makes two promises:

1. **Handoff after acknowledgement.** The admitted registration installs
   `devices[device_id]` without yielding. That is the only place ownership changes.
   It then runs its Push state update and `REGISTERED` acknowledgement while still
   holding the gate. The next connection becomes the owner only after that work has
   finished.
2. **Publication after a later failure.** When a SQLite write returns a snapshot,
   the registration handler records it for publication. If a later write or the
   `REGISTERED` acknowledgement fails, the handler still queues the recorded
   snapshots for admin clients. For example, if storing a fence succeeds but
   marking the job as failed raises an error, the handler still queues the
   fence update. Cancellation after SQLite commits but before the handler receives
   the snapshot can leave that update unpublished.

The gate keeps the newest admitted connection order for each device in memory,
including after disconnect. When an older socket tries a first registration or a
provisional promotion, the gate rejects it and the server closes the socket with
code 1001. A refresh is admitted only on the owning socket. A refresh from a
superseded socket is ignored, and a refresh on the current socket keeps its session.
The gate is released once the ACK has been sent and committed updates have been
queued for publication. Deferred resume rejections, pending cancellations and
reconciliation run outside the gate for the acknowledged session. A replacement
can take ownership during these operations. An individual reconciliation send
already in progress can still hold the Push device lock until its send timeout.
After Push follow-up, the handler checks ownership before marking the device
online, queuing configuration, and starting pending retire and self-update checks.

`devices[device_id]["ws"]` is the connection that receives commands. Once a socket
has registered, `device_ws_handler` uses `_owns_device()` to guard:

- **Inbound frames.** One guard above the message dispatch chain drops every
  device-originated message except `REGISTER` when the socket no longer owns the
  device_id. Without it a leftover socket could release the live connection's transfer
  slot (`DOWNLOAD_COMPLETE`), forward a terminal result (`INSTALL_RESULT`,
  `PUSH_FILES_RESULT`), or consume a self-update verification — finishing the live
  client's job behind its back. `REGISTER` goes through the registration gate above.
- **Teardown.** Only the current owner can remove the live registration, free
  transfer slots, drop the install-dispatch record, or fail a pending self-update
  verification. Registration removal and related synchronous cleanup happen before
  awaiting admin notification. Before the ownership check, a stale socket could
  delete the live registration. The console then showed the device as `offline`,
  and its next `BATTERY_UPDATE` raised `KeyError` and ended the surviving connection
  (issue #70).

## Server Discovery Protocol

STYLY-MDM supports automatic server discovery via UDP broadcast on the LAN.

| Step | Direction | Detail |
|---|---|---|
| 1 | Client → Broadcast | Send `STYLYMDM_DISCOVER` as UTF-8 to `255.255.255.255:7071` (UDP) |
| 2 | Server → Client | Respond with JSON: `{"service": "stylymdm", "ws_url": "ws://<ip>:7070/ws/device", "version": "1.0"}` |

Discovery runs only in Auto-Discovery mode. Every attempt cycle starts with one discovery
exchange, waiting up to 3 seconds for a response. If no server replies, discovery fails
silently and the cycle proceeds against the last discovery cache (or the default URL).
Manual mode retries only the configured WebSocket URL and sends no discovery broadcasts.

> The ports above are the production defaults. A development server/client uses
> port 7081 (discovery) and 7080 (WebSocket) instead — see
> [Running a Dev Environment Alongside Production](#running-a-dev-environment-alongside-production).

### Which address the server advertises

A server machine rarely has one "own" IP: a laptop carries Wi-Fi plus an unplugged
Ethernet port holding a self-assigned `169.254.x.x`, and a Windows host sharing its
connection (ICS) carries `192.168.137.1` alongside its uplink NIC. The address a device
must connect to therefore depends on **which network that device broadcast from**.

So `ws_url` is resolved per request, not at startup. `source_ip_for()` opens a connected
UDP socket toward the requester — `connect()` consults the routing table without sending
a packet — and reports the local address on the interface facing them. Only if that
lookup fails does the server fall back to the first entry of the startup-time
`get_local_ip_addresses()` list.

That list drops link-local (`169.254.0.0/16`) addresses as well as loopback. Link-local
addresses are self-assigned to interfaces that failed DHCP, so they are never reachable
from a device on the real LAN; advertising one strands every client that believes it.

### Startup duplicate-server guard

Because the client takes the **first** discovery response it receives, two
servers sharing a discovery port on the same LAN would split devices between
them nondeterministically. To prevent this, the server probes for an existing
server before it starts: on startup it broadcasts one `STYLYMDM_DISCOVER` and
waits ~1 s. If another STYLY-MDM server answers, the server logs an error naming
the responder's IP and the discovery port, then exits with a non-zero status:

```
[ERROR] Another STYLY-MDM server is already running on this network and
responding on discovery port 7071 (from 192.168.1.42). Refusing to start so
devices cannot connect to the wrong server. Stop the other server, or set
MDM_DISCOVERY_PORT to a different value to run alongside it.
```

Running a dev server alongside production is unaffected: it probes its own
discovery port (7081), does not see production on 7071, and starts normally. The
probe is best-effort — two servers started at the same instant may both probe
before either is answering and miss each other.

## MDM Client Permissions

The MDM client uses the following Android permissions:

| Permission | Purpose |
|---|---|
| `INTERNET` | WebSocket connection to the control server |
| `FOREGROUND_SERVICE` | Run as a persistent background service |
| `RECEIVE_BOOT_COMPLETED` | Auto-start on device boot |
| `ACCESS_NETWORK_STATE` | Monitor network connectivity |
| `ACCESS_WIFI_STATE` | Retrieve the device IP address and read saved Wi-Fi settings with the overlay app-op |
| `CHANGE_WIFI_STATE` | Apply managed Wi-Fi profiles on authorized devices |
| `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` | Request precise location access together on Android 12+ for saved-network reads; the adapter requires the precise grant |
| `ACCESS_BACKGROUND_LOCATION` | Keep saved-network reads and SSID observation available during background policy application on PICO |
| `SYSTEM_ALERT_WINDOW` | Read saved networks on PICO with the `SYSTEM_ALERT_WINDOW` app-op granted during provisioning |
| `DUMP` | Read the current stored MAC randomization policy for Wi-Fi profile updates with the grant applied through ADB during provisioning |
| `WRITE_SECURE_SETTINGS` | Optional ADB grant for applying the managed **Developer options menu** setting |
| `MANAGE_EXTERNAL_STORAGE` | Write downloaded APKs to shared storage so the PICO ToBService can read them for silent install; read/write shared-storage directories for file/folder push (sync); and read shared storage for directory integrity checks (`VERIFY_DIR`) |
| `QUERY_ALL_PACKAGES` | Resolve an arbitrary installed package via `PackageManager` for APK integrity checks (`VERIFY_APK`). On API 30+ package visibility is filtered; an operator may verify any package, so a `<queries>` allowlist cannot cover it. This client is privately distributed (not on Google Play), so the Play-policy restriction on this permission does not apply. |

Battery percentage and charging state are read with Android's standard battery
status APIs (`ACTION_BATTERY_CHANGED` / `BatteryManager`), which do not require
an additional manifest permission.

## Requirements

| Component | Minimum version |
|---|---|
| Python | 3.10 |
| aiohttp | 3.9 |
| Android (MDM client) | API 29 (Android 10) |
| OkHttp | 4.x |
| PICO OS | Business Mode enabled |

## Server Packaging & PyPI Release

The control server is packaged as the `styly-mdm` PyPI distribution (import name
`styly_mdm`). Runtime dependencies and metadata live in `mdm-server/pyproject.toml`;
the web console (`styly_mdm/static/`) ships as bundled package data.

**Runtime data location.** Uploaded APKs (`apks/`) and the device registry
(`device_registry.json`) are written to a data directory, not next to the code (the
installed package lives in read-only `site-packages`). It defaults to the current
working directory and is overridable via `MDM_DATA_DIR` / `--data-dir`. `run.sh`
does `cd mdm-server` first, so the from-source dev workflow keeps writing under
`mdm-server/` as before.

**Not ASGI.** The server is aiohttp and starts a UDP discovery responder in the same
asyncio loop as the HTTP server (`server.run_server`). It must be launched via its own
process (the `styly-mdm` console script, `python -m styly_mdm`, or `uvx styly-mdm`) —
running it under an ASGI server such as uvicorn (`module:app`) would never start LAN
discovery.

**Build & test locally:**

```bash
cd mdm-server
uv sync --extra dev     # editable install + pytest (plain `uv sync` drops the dev extra)
uv run pytest           # smoke tests
uv build                # sdist + wheel into dist/
```

For registration-sensitive and console checks, run from `mdm-server`:

```bash
uv run pytest -q tests/test_self_update.py tests/test_retire.py tests/test_duplicate_connection.py
node --test tests/test_push_jobs_v1_console.js
```

For Android unit tests and a development APK build, run from `mdm-client`:

```bash
./gradlew testProdDebugUnitTest assembleProdDebug
```

**Versioning.** The package version is derived from the `vX.Y.Z` git tag via
`setuptools-scm` — the same tag the APK release flow uses, so server and APK share one
version. There is no hardcoded version to bump.

> **The version is frozen at install time, not at run time.** `styly_mdm.__version__`
> reads `importlib.metadata.version("styly-mdm")`, so the value setuptools-scm computes is
> baked into the installed package's metadata when you install it. A new tag or a plain
> `git pull` does **not** change what an already-installed server reports (and the console
> shows the server's version via `SERVER_INFO`) — you have to reinstall. Worse, `run.sh`
> runs from `mdm-server/`, which puts that directory on `sys.path[0]`, so a stale
> `mdm-server/styly_mdm.egg-info/` there **shadows every venv's dist-info** — recreating
> the venv alone will not help. After any version bump, force a clean recompute:
>
> ```bash
> cd mdm-server && rm -rf styly_mdm.egg-info && uv sync --extra dev
> ```
>
> Verify with `uv run python -c "from styly_mdm import __version__; print(__version__)"`.
> A server left behind shows up in the console as the top-bar version turning **red** — but
> only once a client on a newer `major.minor` is actually `online` (offline / `updating` /
> unknown-version devices never trigger it). Restart the running server afterwards, since
> `__version__` is read once at import.

**Release automation.** `.github/workflows/publish-pypi.yml` runs on the same
`release: published` event as the APK build (`release.yml`): a human publishes the
draft created by `release-version-bump.yml`, which fires both builds. It builds,
tests, then publishes in two stages using **Trusted Publishing (OIDC)** — no tokens:

1. **Test PyPI** — automatic after build.
2. **PyPI** — automatic once the Test PyPI upload succeeds. There is no approval step:
   publishing the release is the human gate (same as STYLY-NetSync), so anyone with
   write access can ship a release end to end.

A `workflow_dispatch` run does a Test PyPI-only dry run.

**One-time maintainer setup (required before the first publish):**

- On **Test PyPI** and **PyPI**, add a Trusted Publisher for this repo: workflow
  `publish-pypi.yml`, environment `testpypi` / `pypi` respectively (use a "pending
  publisher" since the project doesn't exist yet).
- In the repo's **Settings → Environments**, create `testpypi` and `pypi`, both
  without protection rules (the environments exist only to scope the Trusted Publishers).

**Verifying a Test PyPI build.** Since a real release goes to PyPI without pausing, do
any install check *before* publishing the release: run the `workflow_dispatch` dry run,
then install the package into a throwaway environment and actually start it:

```bash
# Install from Test PyPI. Two flags matter:
#   --extra-index-url : runtime deps (aiohttp, ...) live on real PyPI, not Test PyPI,
#                       so --index-url alone fails to resolve them.
#   --pre             : Test PyPI only ever has dev builds (e.g. 0.2.1.devN).
python -m venv /tmp/styly-test && source /tmp/styly-test/bin/activate
pip install --index-url https://test.pypi.org/simple/ \
            --extra-index-url https://pypi.org/simple/ --pre styly-mdm

# Start it on non-default ports with a throwaway data dir (so it never clashes with a
# real 7070/7071 server), then smoke-test HTTP and UDP discovery:
MDM_WS_PORT=17070 MDM_DISCOVERY_PORT=17071 styly-mdm --data-dir /tmp/styly-data &
curl -s -o /dev/null -w 'HTTP %{http_code}\n' http://127.0.0.1:17070/   # -> HTTP 200
python - <<'PY'
import socket
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(3)
s.sendto(b'STYLYMDM_DISCOVER', ('127.0.0.1', 17071))
print('discovery:', s.recvfrom(1024)[0].decode())   # -> {"service": "stylymdm", ...}
PY
```

A clean run — `HTTP 200`, a discovery JSON reply advertising the WS port, and a
freshly created `/tmp/styly-data/apks/` — confirms the published artifact installs and
runs. Only then publish the release.

## Quick Install permission grants

The console captures **Grant all supported permissions, including special access** at dispatch, before upload. It defaults
to on for each new distribution, including updates. Treat an APK update as a new
access decision. A new microphone request or special access such as all-files access
is included. Use trusted APKs and restrict console access to trusted operators.

Only JSON boolean `true` in `INSTALL_APK.grant_permissions` opts in. The server passes
the same choice to every target in `EXECUTE_INSTALL`. A missing field, an older server
or an unchecked box leaves permissions alone. The MDM self-update path is excluded.
Upgrade the console, server and headset client together to use grants. There is no
database migration or new Android manifest permission.

After a successful ordinary install, the client checks the installed version and
SHA-256 of the installed base APK against the dispatched upload. This adds a local
read of the installed file after the transfer slot is released. Missing hashes,
shared UIDs or a package change prevent verified completion. Android's package
metadata supplies the requests and protection flags. Runtime and development
permissions require both the stored `REQUESTED_PERMISSION_GRANTED` flag and a
successful PackageManager permission check. Special access uses named AppOps.
When an explicit UID mode exists it takes precedence over the package mode.
Repair an existing UID override only for an unshared UID. Otherwise use the
package scope and read the effective mode again. Normal and signature-only permissions without an applicable grant
path are counted separately. Unknown eligibility is reported as incomplete.
Checks cover grant state, not every OS policy or hardware prerequisite for using a feature.

The headset connects only to its own `127.0.0.1:5555` for fixed user-0 grant and
AppOps commands over ADB shell v2. No keys, pairing, ADB settings changes or
operator-supplied shell text. A closed port or authentication challenge leaves
installation intact. Verify that local ADB is available on the intended firmware
before a fleet rollout. Re-distribute the APK to retry. No boot-time retries.

`INSTALL_RESULT.status` reports installation immediately. Success carries
`permission_status` of `skipped` (not requested) or `pending` with a new
`permission_id`. The subsequent `INSTALL_PERMISSION_RESULT` has the same ID.
`complete` means all applicable grants verified. `incomplete` includes reasons
in `permission_detail`. A missing status from an older client or no follow-up
within three minutes is unverified. A late report updates only a matching
device and permission ID. The Activity Log records results even after a newer job.
A partial failure preserves successful grants. There is no rollback.

### Quick Install device regression checks

On a PICO 4 Ultra Enterprise running PUI 5.15.7 (API 34), use a disposable APK
with a unique package and UID. Check both the console events and the target
app's own permission state. For each update, keep the same signing key.

1. Install with grants off, then repeat with grants on. Check camera, DUMP,
   all-files access, overlays and write settings. Read special access from the
   target app as well as AppOps.
2. Add microphone and foreground/background location. Verify the update
   grants all four additions. Add notifications and WRITE_SECURE_SETTINGS
   with grants off, then enable grants on the next update. Check the stored
   runtime grant in `dumpsys package`. On this firmware a notification
   permission check alone returned success even with the grant unset.
3. For all-files access, set an explicit UID denial on the disposable app
   while its package mode allows access. Confirm the app reports false.
   Reinstall with grants on and confirm the UID mode and the app both allow it.
4. Include an unknown permission, or direct a test build at a closed loopback
   port. Confirm installation succeeds and the matching permission result is
   incomplete. Restore the normal build and redistribute to verify recovery.
