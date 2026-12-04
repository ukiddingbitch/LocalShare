# LocalShare Python

Share original files, images, text and links over a reachable local network. The host is controlled in a browser; no LocalShare desktop app or Java is needed. Internet is not needed for sharing.

## Requirements

- A working Python **3.11 or newer**, with asyncio, SSL and compatible binary wheels for its OS/ABI. Windows and Debian are the intended platforms; Windows CPython 3.12 x64 is tested. Other versions/architectures and native Debian execution remain unverified.
- **pip for the same Python**, only when dependencies need preparing or repairing. Windows: `py -3 -m ensurepip --upgrade`, or repair the official Python installation. Debian: ask the administrator to install `python3-pip` through apt. Installing that OS prerequisite may need an administrator; LocalShare dependency setup itself does not.
- A writable extracted folder and sufficient disk space. Keep the complete folder together. A headless Debian host needs no browser; use a browser computer with Python and an SSH client for administration.

## Start

**Windows:** extract the ZIP, then double-click **start.cmd**. Or from that folder:

```bat
start.cmd
```

**Debian:** extract the ZIP, open a terminal in its LocalSharePython folder, then:

```sh
sh ./start.sh
```

You can also run `python server.py` on Windows or `python3 server.py` on Debian; both use the same preparation. The launchers locate Python automatically, independent of the current working directory. Paths with spaces and Unicode are supported. A copied/broken `.venv` is ignored.

The first run installs SHA-256-verified, exact-version dependencies into **.deps** beside the project, without creating/activating a virtual environment. It never installs into the system Python, uses root, or bypasses PEP 668. Windows CPython 3.12 x64 uses included offline wheels first. Other compatible combinations need internet on first setup. Missing wheels can fall back to hash-verified PyPI packages; a corrupt offline wheel is rejected. Hash checks stay enabled.

Later starts verify the Python/ABI/platform, lock hash, dependency files and imports. A valid installation is reused **without pip or internet**. Incompatible, missing or damaged dependencies are rebuilt before starting the server; incomplete installations are never selected. Older complete generations remain available to already-running processes. To reclaim them, stop every LocalShare process and delete only `.deps`; the next start prepares it again.

## Host dashboard and clients

After the control listener starts successfully, your default browser opens the authenticated host dashboard at **http://127.0.0.1:8081**. Choose the private network and click **Start sharing**. Other devices on a reachable Wi-Fi/Ethernet/hotspot network open the **displayed LAN URL**, normally port 8080, then enter the PIN or scan the one-use QR invitation. Guest isolation/firewall rules can block access. Share the LAN URL, not the control URL.

Keep the terminal open. **Ctrl+C** exits; **Enter** reopens the authenticated dashboard. **Stop sharing** closes the client listener and revokes sessions while the control dashboard stays available. A plain loopback URL does not grant host rights. No privileged invitation is written to logs or printed into terminal history.

## Debian without a graphical interface

On the Debian host, from the extracted folder:

```sh
sh ./start.sh --headless
```

Headless mode is also selected automatically when DISPLAY/WAYLAND_DISPLAY are absent. Keep this terminal/session running. On a computer with a browser, Python and an SSH client, extract the same ZIP and run:

```bat
py -3 scripts\open_remote.py user@debian apps/LocalSharePython
```

On Linux use `python3 scripts/open_remote.py user@debian apps/LocalSharePython`. Replace user/host and the remote project path (relative to that SSH user's home, or absolute). SSH must already be reachable; normal SSH host verification and login remain enabled. Use the same OS account that runs the server. No pip/dependencies are needed for this browser helper.

The helper opens a loopback-only SSH tunnel and privately obtains a one-use, five-minute invitation through an owner-only Unix socket, then opens the browser. The administration listener stays on 127.0.0.1. No token is stored in a file, printed or added to SSH command arguments. Keep the helper terminal open while using the panel; Ctrl+C closes the tunnel without stopping the Debian server.

If local port 8081 is occupied, start the server with `--control-port 8091` and pass the same option to the helper. If using a custom workspace, give both server and helper the same absolute `--data-dir`. Clients still use the server's displayed LAN URL after **Start sharing**; an admin tunnel does not expose the sharing port to the internet. Real Debian/Unix-socket/SSH integration remains unverified on this Windows test machine.

Options: `python server.py --help` (Debian: `python3`). `--no-browser` suppresses automatic opening; `--control-port` changes 8081, `--port` changes 8080, `--data-dir` chooses a separate private workspace. Optional `--cert` and `--key` configure public TLS with client-validated certificates.

## Permissions, storage and security

- The host can delete/clear all items and disconnect clients. Clients can delete/cancel only their own items; everyone paired can read the room. Identity is random, not based on IP. Up to **8** client sessions.
- **100 GiB managed workspace**, **25 GiB per client** and **25 GiB per file**, subject to free space. These are limits, not preallocated storage. A 256 MiB disk reserve remains, with admission/write checks. Text: 1 MiB/item, 8 MiB total; 1,000 history items.
- Browser uploads create copies. Host original-path references avoid a second payload copy; deleting a reference never deletes the original. Keep originals accessible and unchanged. Stop/restart retains completed history and revokes sessions.
- Bounded streaming, progress/cancel, SHA-256 metadata, ZIP export and offset-range download resume remain available. Upload resume is not implemented.
- **Default HTTP is unencrypted. Use a trusted private network; do not expose the server to the internet.** PIN/QR is access control, not encryption. No cloud, account, telemetry, automatic firewall/router changes or certificate imports. See [SECURITY.md](SECURITY.md).

History is stored in the user's LocalSharePython application-data directory, outside the distribution folder. Moving the folder does not migrate that history to another computer.

## Troubleshooting

| Problem | Action |
| --- | --- |
| Missing/old Python | Install/repair Python 3.11+, enable the Windows launcher/PATH, or use a supported Debian Python. The launcher reports this before installing packages. |
| Missing pip | Follow the platform prerequisite above; do not use `--break-system-packages` or global dependency installs. |
| Offline setup fails | Included wheels are only Windows CPython 3.12 x64. Other compatible environments need initial internet. Restore the ZIP if a wheel hash fails. |
| Dependency/network/permission error | Read the reported pip cause; check connectivity, free space and folder write access. Retry the launcher; partial installs are discarded. |
| Port or workspace already in use | Use the existing server or stop it. A separate instance needs a different `--control-port`, `--port` and `--data-dir`. |
| Browser did not open / dashboard locked | Set a default browser and press Enter, or rerun the SSH helper for headless Debian. The bare URL cannot unlock host controls. |
| Clients cannot connect | Start sharing, use the displayed LAN address and check network isolation/firewall permissions. |

## Development and distribution

Prepare once with the launcher. Run tests using the same interpreter and selected .deps generation (see tests/bootstrap test helpers), or invoke `python -c "import sys; from scripts.launch import ensure_dependencies,activate_dependencies; activate_dependencies(ensure_dependencies()); import unittest; unittest.main(module=None,argv=['unittest','discover','-s','tests','-v'])"` from this folder. On Debian replace `python` with `python3`. Optional browser checks: tools/README.md.

Build a clean release and Git-ready source tree with `python scripts/package.py`. Source clones first need the matching `wheelhouse/windows-cp312-amd64` directory extracted from this version's release ZIP; the packager verifies all 13 wheels against the lock. It writes a new `dist/1.0.1/` directory, deterministic ZIP and SHA256SUMS.txt. Only allowlisted source/runtime/legal files are included; .deps, .venv, data, caches and internal reports are excluded. Re-running with another fresh `--output dist/NAME` produces the same ZIP bytes from the same inputs. Offline wheels belong in the release ZIP, not the Git source export.

MIT licensed. Preserve LICENSE, THIRD_PARTY_NOTICES.md, licenses/ and wheel notices when redistributing. See [CHANGELOG.md](CHANGELOG.md).
