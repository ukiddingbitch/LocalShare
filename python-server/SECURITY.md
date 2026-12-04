# Security

LocalShare is for a trusted private network. Default HTTP exposes content and credentials to interception, captured-cookie replay and response modification. PIN/QR pairing does not encrypt traffic. Do not expose the server to the internet. Optional public TLS requires correct certificate validation by clients.

Host administration uses a separate authenticated loopback listener. A plain control URL, client PIN or source IP never grants host rights. Invitations are short-lived and sessions expire/revoke on Stop. Everyone paired can read the room; clients may delete only their own content and the host may delete everything. Downloaded copies cannot be revoked.

Headless Debian uses a private Unix socket restricted by owner permissions and Linux peer UID checks. The browser helper carries a single-use, five-minute invitation through the standard encrypted SSH channel and opens only the matching loopback URL. SSH host verification remains enabled; do not share the SSH account. No control listener is exposed on the LAN, and no secret-bearing URL is printed or stored by the helpers. A compromised local user/SSH account can already control that user's server. Native Debian IPC/SSH integration still needs real-system validation.

Only explicitly shared content is exposed. Host-only original references are read-only and never deleted by history operations. Managed data is private to the OS user, not application-encrypted or securely erased. Treat received files and external viewers as untrusted.

The .deps bootstrap checks exact locked versions, SHA-256 hashes, runtime/ABI compatibility, file integrity and isolated imports. It publishes only complete installations. This assumes a trusted local user/project folder and Python installation; a user who can modify the code or manifest already controls the host. It does not sandbox malicious local applications or files. Pip uses a project target, never global/system installation. Keep the Python/browser/OS patched.

100 GiB workspace, 25 GiB client/file limits, disk reserve, timeouts and bounded I/O reduce exhaustion risk; they do not guarantee availability against a hostile network. aiohttp protocol guards intentionally depend on pinned internals and need review/tests on upgrades. Large-file limits were checked with virtual inputs, not physical 25 GiB transfers.

Do not publish private files, invitations, cookies or exploit-sensitive details in public issues. Use GitHub private vulnerability reporting if the repository enables it, or a private maintainer contact if provided. Native Debian/PEP 668 behavior and other Python/ABI combinations require real platform validation; static/mock checks are not certification.
