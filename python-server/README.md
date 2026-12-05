# LocalShare Python

Share files, images, text and links over your private local network. Run the server on Windows or Linux; connecting devices need only a browser. No cloud, account or Java.

## Start

Requirements: compatible Python **3.11+**, pip for initial setup, an eligible private Wi-Fi/Ethernet address, and a writable extracted folder. On Debian/Ubuntu, install Python and pip through the OS package manager if missing. The application never installs into system packages, needs root, or bypasses PEP 668.

On Lubuntu/Debian, from this folder:

```sh
sh ./start.sh
```

On Windows, double-click **start.cmd**. The first run prepares hash-pinned dependencies in project-local **.deps**, without a virtual environment. A copied/broken .venv is ignored. Windows CPython 3.12 x64 release wheels support offline setup; other compatible platforms need initial internet access. Ready dependencies are reused without pip/internet; damaged/incompatible dependencies or a changed lock trigger atomic repair.

The server automatically selects an eligible private LAN interface, starts sharing and prints **one complete owner URL**, for example:

```text
http://SERVER_IP:8080/manage/#bootstrap=ONE_USE_OWNER_KEY
```

**Open the entire printed URL in the browser on your Windows PC. No SSH, client-side Python, helper script or local GUI is needed.** Sharing is already running; the host dashboard shows the regular client URL, PIN and QR code. Other devices use those client details. Keep the server terminal open; Ctrl+C stops it.

The owner URL is a secret, valid for five minutes and one use. Open it **once**; this browser is remembered automatically, without a password or checkbox. Next time open just `http://SERVER_IP:8080` or `/manage/`, including after browser/server restarts. The root address redirects a remembered owner to the dashboard. Do not share the startup link with clients or post it in issues/logs.

Browser trust uses an HttpOnly, SameSite=Strict cookie, renewed during use, valid for up to one year without use. Its token hash and CSRF value are stored in the private workspace's owner-browsers.json; the bearer token is not stored on disk by the server. Keep that workspace across upgrades. Deleted cookies, private browsing, a different browser or changed server IP require a fresh startup link; knowing the IP alone never grants owner rights. Up to 32 remembered owner browsers may coexist. No extra sign-in/remember option is shown.

Stop sharing revokes clients and cancels transfers, but keeps the owner dashboard reachable. Network loss closes the LAN listener and revokes client sessions while retaining owner browser trust. Recovery uses only the same selected address and prints a fresh owner URL for unverified browsers; remembered owners can use the regular address. Manually stopped sharing remains stopped after network recovery.

## Options and troubleshooting

- `python3 server.py --help` (Windows: `python server.py`) uses the same dependency preparation as the launchers.
- `sh ./start.sh --bind 192.168.1.20` selects an eligible local address when the computer has multiple network adapters. The server prioritizes physical IPv4 adapters over bridges. Restart to change the selected interface.
- `--port 8090` changes the default LAN port 8080. `--data-dir /absolute/path` selects a separate private workspace. Already-running instances need distinct workspace and ports.
- `--headless` is optional: normal LAN startup already needs no GUI. `--no-browser` is accepted for compatibility; normal LAN startup never opens a browser automatically.
- If the link cannot be reached, check the selected IP, same reachable LAN, client isolation and firewall permissions. The app does not change firewall/router rules. Do not open router forwarding to the internet.
- Missing pip: Windows `py -3 -m ensurepip --upgrade` or repair Python; Debian/Ubuntu install `python3-pip` through the system administrator. Python must be 3.11+; install a supported OS/runtime rather than bypassing package protections.
- Read setup errors for missing compatible wheels, hash failure, network/disk/permission problems. Restore the release ZIP if a bundled wheel is corrupted. Remove .deps only while every LocalShare process is stopped to force a clean preparation.

## Permissions, storage and security

Up to **8** paired clients. **100 GiB managed storage**, **25 GiB per client/file**, subject to free space and disk reserve; these limits do not preallocate storage. Text: 1 MiB/item and 8 MiB total; 1,000 items. Streaming, SHA-256 metadata, progress/cancel and offset-range download resume are retained; upload resume is not implemented.

The owner may delete/clear all shared items and disconnect clients. Clients can delete/cancel only their own items; everyone paired can read the shared room. Bare IP access, the client PIN, source IP or a claimed role never grants owner rights. Browser uploads create copies from the browser computer. Remote LAN administration cannot publish arbitrary server filesystem paths. Existing explicitly shared original references remain readable and are never deleted by history operations.

**Default HTTP is unencrypted, including owner credentials. Use only a trusted private network.** Anyone intercepting the owner URL/session may gain room-management rights. SSH is no longer needed for default startup. Optional --cert/--key require a properly validated TLS certificate; no trust bypass/import is installed. See [SECURITY.md](SECURITY.md).

History and browser trust are in the user's LocalSharePython application-data directory, outside the distribution folder. Restart retains both but revokes paired client sessions. Moving the source folder does not migrate them to another computer. To revoke all remembered owners, stop the server, remove owner-browsers.json from the private data directory, restart and verify your browser with the new startup link. POST /api/logout with the owner cookie and CSRF revokes just that browser; there is no automatic logout button in the LAN owner UI.

## Advanced legacy local control

`sh ./start.sh --local-control` retains the separate loopback dashboard on 127.0.0.1:8081 and manual Start sharing. Add --headless to use the existing owner-only Unix socket/SSH helper on a Linux server. On a browser computer: `python scripts/open_remote.py user@host LocalShare/python-server` (Windows may use py -3). Match custom --control-port and absolute --data-dir at both ends. This optional mode retains local original-path selection; it is not needed for direct LAN startup.

## Development and release

Run source tests from this folder with the same interpreter and active .deps:

```sh
python3 -I -S -c "import sys; sys.path.insert(0,'.'); from scripts.launch import ensure_dependencies,activate_dependencies; activate_dependencies(ensure_dependencies()); import unittest; unittest.main(module=None,argv=['unittest','discover','-s','tests','-v'])"
```

On Windows use python instead of python3. Browser checks are described in tools/README.md. Windows loopback/browser testing does not prove a physical Linux/LAN deployment; other Python ABIs and physical 25 GiB transfers need real-system validation.

`python3 scripts/package.py` creates deterministic dist/1.0.3/ source/release bundles and SHA256SUMS.txt. Source clones first need the matching wheelhouse/windows-cp312-amd64 from the release ZIP. Environments, data, browser credentials, caches and internal reports are excluded. Application code is MIT; preserve LICENSE, THIRD_PARTY_NOTICES.md and dependency notices. See [CHANGELOG.md](CHANGELOG.md).
