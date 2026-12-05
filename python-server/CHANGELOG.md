# Changelog

## 1.0.3 — 2026-12-05

- Remember an owner browser automatically after its first one-use startup link. Return using only the server IP and port or /manage/, including after browser/server restarts and network recovery; no password, checkbox or routine re-verification.
- Redirect remembered owners from the root URL to the dashboard. Keep unverified visitors on the client pairing page and preserve separate owner/client/loopback authorization.
- Persist only owner token hashes, CSRF values and expiry metadata in private atomic storage. Use a one-year HttpOnly cookie renewed during use; keep bootstrap links one-use/five-minute. Client sessions still revoke on Stop/restart.
- Preserve existing ownership, quotas, raw-path restrictions, dependency preparation and legacy local-control behavior. Add durable-trust, renewal, revocation/failure and real Chromium close/reopen/server-restart regression coverage.

## 1.0.2 — 2026-12-04

- Default startup automatically starts private-LAN sharing and prints one single-use owner URL. Open the full link from any browser computer; no SSH/client helper or manual Start sharing is needed.
- Keep separate LAN-owner/client/loopback credentials and server-enforced ownership. Stop sharing leaves the owner portal reachable; network loss revokes credentials and recovery prints a new link on the same address.
- Keep arbitrary server-path references loopback-only. LAN owner privileges apply to the shared room, not arbitrary server files.
- Prefer physical IPv4 adapters over bridges; optional --bind selects another eligible local IP. Retain the former SSH workflow only under --local-control.
- Preserve dependency preparation, quotas, existing UI and legacy local-control behavior.

## 1.0.1 — 2026-12-04

- Replace virtual-environment startup with hash-verified project-local .deps, using the detected Python for preparation and serving.
- Detect Python 3.11+ on Windows and use python3 on Debian; support moved folders, Unicode/spaces and launch from another working directory. Ignore copied/broken .venv directories.
- Validate runtime/ABI/platform and lock/file hashes; atomically publish complete installations, serialize setup and recover incompatible/damaged dependencies. Reuse prepared dependencies offline.
- Prefer supplied Windows CPython 3.12 x64 wheels; retain hash-verified online setup for other compatible environments. Use pip --target without changing system packages or bypassing PEP 668.
- Route direct server.py invocation through preparation. Open the dashboard after a successful listener start; give actionable runtime/pip/port/workspace errors.
- Add headless Debian control through an owner-only Unix socket and SSH browser helper; keep administration loopback-only and invitations out of files/logs/arguments. Host invitations expire after five minutes and one use.
- Increase managed storage from 20 to 100 GiB and per-file/per-client limits from 10 to 25 GiB. Keep bounded streaming, free-disk protection and ownership rules.
- Build reproducible allowlisted source/release bundles; exclude environments, dependency caches, user content and internal developer artifacts.

## 1.0.0

Initial browser-controlled Python host with independent loopback administration, private-LAN client sharing, durable history, original-file references, quotas, revocation and host/client ownership controls.
