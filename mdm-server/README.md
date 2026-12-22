# styly-mdm

The control server for **STYLY-MDM** — a lightweight Mobile Device Management
system for Location Based Experience (LBE) VR headsets. It bridges PICO VR HMDs
and a browser-based admin console, letting you launch apps and install APKs on
many headsets at once over the LAN.

> STYLY-MDM is designed for use within a local area network (LAN). It has no
> authentication. **Do not expose the server to the public internet.**
> Restrict server access to trusted devices and operators when deploying Wi-Fi
> settings. Anyone who can reach the package editor can read saved Wi-Fi passwords
> across packages, including unassigned packages and settings with Manage off.
> Restrict management routes to operators when venue devices have a different trust level.
> The device connection also trusts the reported Device ID. A client claiming an
> assigned ID can receive that device's Wi-Fi credentials.

## Install & run

Run without cloning the repository:

```bash
# One-off, no install (recommended):
uvx styly-mdm

# Or install, then run:
pip install styly-mdm
styly-mdm
```

The server starts on port **7070** and prints its LAN IP addresses. Open
`http://<server-ip>:7070` in a browser for the web console. Devices on the LAN
discover the server automatically via UDP broadcast (port **7071**).

On Windows, the server automatically uses buffered file transfers so APKs
larger than 2 GiB can download without setting `AIOHTTP_NOSENDFILE` manually.
The APK upload limit remains 4 GiB.

## Configuration

A command-line flag overrides the corresponding environment variable.

| Option | Env var | Flag | Default |
|--------|---------|------|---------|
| HTTP/WebSocket port | `MDM_WS_PORT` | `--port` | `7070` |
| Additional DNS names for the admin console and API | `MDM_ADMIN_HOSTS` | — | none |
| UDP discovery port | `MDM_DISCOVERY_PORT` | — | `7071` |
| Data directory (APKs, Push jobs/artifacts, device registry) | `MDM_DATA_DIR` | `--data-dir` | current directory |
| Simultaneous device downloads, server-wide | `MDM_MAX_CONCURRENT_TRANSFERS` | `--max-concurrent-transfers` | `5` |
| APK transfer timeout in seconds | `MDM_TRANSFER_TIMEOUT` | — | `600` |

The admin console accepts `localhost`, loopback addresses and the server's LAN
IP addresses by default. To use a local DNS name, set `MDM_ADMIN_HOSTS` when
starting the server, for example `MDM_ADMIN_HOSTS=mdm.local,mdm.office.example uvx styly-mdm`.
Use exact hostnames without a scheme or port. Headsets can keep their existing server URLs.
If the console is opened at an address that is not allowed, it shows a message
naming `MDM_ADMIN_HOSTS`, and the server logs a warning for that host.

The data directory holds everything the server persists: uploaded APKs
(`<data-dir>/apks/`), Push metadata (`<data-dir>/push_jobs.sqlite3`),
artifacts (`<data-dir>/push-artifacts/`) and upload work (`<data-dir>/push-work/`), and the device
registry (`<data-dir>/device_registry.json`). It defaults to the directory the
server is started from, so `uvx styly-mdm` in a fresh directory comes up with no
devices or groups.

Configuration packages and group references share this registry. Wi-Fi
passwords are plaintext. Protect the file and its backups. A registry from an
earlier release keeps its groups and starts with no packages.
See [the package contract](../docs/DEVELOPMENT.md#configuration-packages).

Transfer throttling bounds how many devices download at once — one server-wide
pool shared by APK installs, Push/Sync jobs and venue map downloads. Venue maps
use the same resumable HTTP transfer as Push Files.

The server always accepts both scheme-less serial clients and GUID clients; no
identity-mode setting or database reset is required. Serial clients are limited to
APK installation/update (including MDM self-update); other device commands and
Push/Sync require a GUID client. Provisional connections are status-only.

After updating, a GUID client registers as a new device without automatic label,
group, or history migration. Old serial records remain until explicitly forgotten.
An old serial that does not return reports an `untracked` update, not confirmed success.

Only one server may answer discovery on a given port: the server probes on
startup and exits if another STYLY-MDM server already responds on its discovery
port. Run a second server alongside the first by giving it a different
`MDM_DISCOVERY_PORT` and `MDM_WS_PORT`.

You can also start it as a module: `python -m styly_mdm`.

## Documentation

Full documentation, protocol references, and the Android MDM client live in the
project repository: <https://github.com/styly-dev/STYLY-MDM>.
