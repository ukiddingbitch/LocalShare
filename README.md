# LocalShare

Share text, links and original files over a local network. Run an Android, desktop or Python host; other devices only need a browser. No accounts, cloud service, ads or telemetry.

| Host | Version | Start |
| --- | --- | --- |
| Android | 1.1.0 preview | Install `LocalShare-1.1.0-preview.apk`, open LocalShare, tap **Start server**. Android 8+ required. |
| Windows desktop | 1.1.1 | Extract `LocalShare-1.1.1-windows-x64.zip`; run `LocalShare/LocalShare.exe`. Keep `app` and `runtime` beside it. No installed Java required. |
| Linux desktop | 1.1.1 | Extract `LocalShare-1.1.1-linux-x64.tar.gz`; run `./LocalShare/localshare` in a graphical desktop session. Native Linux execution is not yet verified. |
| Python / browser dashboard | 1.0.1 | Extract `LocalSharePython-1.0.1.zip`; run `LocalSharePython/start.cmd` on Windows, or `sh start.sh` on Linux. Python 3.11+ required; Windows / Python 3.12 x64 tested. |

Download packages from this repository's **Releases**. Source code is in `android/`, `desktop/` and `python-server/`.

## Connect

1. Connect the host and clients to a reachable local network: Wi-Fi, Ethernet through the same router, or a hotspot. Internet is not required; guest/client isolation or firewall rules may block access.
2. Start sharing on the host. Open its displayed LAN URL on the client and enter the temporary PIN or scan the one-use QR invitation.
3. Use file selection, drag/drop, paste or text sharing. Stop the host when finished. Completed history stays on the host until deleted.

For Python, the local host dashboard opens at `http://127.0.0.1:8081` by default. Choose a network and click **Start sharing**. Clients use the separate displayed LAN URL, normally port 8080. Keep the terminal running; **Ctrl+C** exits. Press **Enter** in that terminal to reopen the dashboard. The loopback URL alone does not grant host access. Headless Debian starts with `sh start.sh --headless`; use the SSH browser helper on another computer as described in [Python instructions](python-server/README.md#debian-without-a-graphical-interface). SSH protects administration; default LAN sharing remains unencrypted HTTP.

## Permissions and storage

- The host can delete all shared items, clear history and disconnect clients. A client can delete/cancel only its own items; everyone paired can read the shared room. Rights are enforced by the server, independently of IP address.
- Up to 8 client sessions. Android/native desktop: 10 GiB/file, 20 GiB managed workspace, 10 GiB/client. Python: 25 GiB/file, 100 GiB managed workspace, 25 GiB/client; text 1 MiB/item and 8 MiB total; 1,000 history items. Storage availability can impose lower limits.
- Transfers stream through bounded buffers. Interrupted uploads are discarded; download resume supports `Range: bytes=OFFSET-`. Upload resume is not implemented.
- Browser uploads create a managed copy. Android durable document access and desktop/Python host-selected original references can avoid a second payload copy. Removing a reference never deletes the original. Keep referenced files accessible and unchanged while sharing.

## Security

**Default HTTP is unencrypted.** PIN/QR authentication does not stop network interception, cookie theft or response modification. Use a trusted private network; do not expose this service to the internet.

Invitations expire after 5 minutes; sessions after 12 hours or revocation/Stop. New pairing creates a new owner identity. No permanent trusted-device credentials are issued over default HTTP. Python administration is restricted to a separately authenticated loopback listener. Optional supplied desktop/Python TLS requires proper client certificate validation.

The provided Android APK is an evaluation build signed with a development key, not a production signing identity. No private signing keys are included. Received files remain untrusted. No router forwarding, firewall rule or certificate trust is changed automatically. See [SECURITY.md](SECURITY.md).

## Build and verification

See [build instructions](docs/BUILDING.md). Android requires an Android SDK/JDK; desktop requires a JDK; Python dependencies install into the project-local .deps directory without a virtual environment. First dependency setup may need internet. The Python release includes offline Windows CPython 3.12 x64 wheels; the source repository does not vendor them.

Verified on Windows 11 x64: 26 shared-core tests, 9 desktop tests, 65 Python tests, Android 17 emulator and browser flows. Windows portable launcher/icon checks passed. Linux packages were assembled/inspected; native Linux, physical iPhone/Safari, physical multi-GB transfers and Wi-Fi throughput remain unverified. These checks are not a security certification or maximum-speed guarantee.

MIT licensed; bundled dependencies and runtimes retain their own [notices](THIRD_PARTY_NOTICES.md).
