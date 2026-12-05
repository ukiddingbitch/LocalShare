# Security

LocalShare is a trusted-LAN sharing tool, not an internet file server.

## Transport and access

- Default HTTP does not encrypt content or credentials. A network observer/intermediary can read content, replay captured cookies or modify responses. Pairing is access control, not transport security.
- Optional desktop/Python TLS uses an owner-provided certificate/key. Clients must validate that identity; no automatic trust import or warning bypass is provided. Python 1.0.3 uses a long-lived owner cookie even over default HTTP; interception can grant owner access across restarts until revocation or expiry.
- PIN/QR invitations expire after 5 minutes. PIN attempts are limited globally; a valid high-entropy one-use QR invitation remains an alternative. Paired client sessions expire after 12 hours or revocation/Stop. Identity is random, not based on IP.
- Clients can read the shared room, add content and delete/cancel only their own items. The host can clear/delete all and revoke clients. Server-side checks and final mutation gates protect those boundaries.
- Python defaults to a private-LAN owner portal with a one-use startup capability and separate owner/client credentials. Optional --local-control retains independent loopback administration. Neither a client PIN nor a claimed role/IP grants owner rights. Cookies are not port-isolated; a trusted local OS/browser environment is assumed.

## Files and resources

Only explicitly shared content is exposed. Host-only original-path selection is not a public filesystem API. Names/IDs are validated; user text is rendered as text; origin/CSRF/Host restrictions and response headers are applied. Arbitrary received files, image decoders and external viewers remain attack surfaces. Keep OS/browser/runtime patches current.

Original references are read-only and never deleted by history operations. Managed copies are private to the application/account, not application-encrypted or securely erased. Already downloaded data cannot be revoked. Stop/restart retains completed history and remembered Python owner trust but revokes paired client sessions. Browser/export destinations are independent of host cleanup.

Quotas, resource admission, request deadlines and bounded streaming reduce exhaustion risk; they do not guarantee availability against a hostile LAN or malicious paired client. Kotlin hosts retain NanoHTTPD 2.3.1 with guarded raw-body routes; its age/maintenance and parser risk remain material. Python guard.py intentionally adapts pinned aiohttp internals and must be reviewed/tested on upgrades.

## Coverage and reporting

Tests cover ownership, authorization, CSRF/Host/Origin, same-IP identities, revocation races, storage failures and protocol bounds. No zero-vulnerability, secure-network, malware-detection or universal platform claim is made. Native Linux, physical mobile browsers, large physical files and long-duration behavior need further validation.

Do not post credentials, private files or exploit-sensitive details in a public issue. If the repository provides GitHub private vulnerability reporting, use it; otherwise use a private contact explicitly supplied by the maintainer. Routine reproducible bugs can be reported with synthetic data.


Python 1.0.3 automatically remembers a browser after its one-use foreground startup link. Return using the regular server IP/port or /manage/ after restarts. Owner trust uses an HttpOnly, SameSite=Strict cookie valid for one year without use and renewed during use; the private workspace stores only token hashes, CSRF values and timestamps. Cookies deleted/expired, a new browser or a changed server IP require a new startup link. Removing owner-browsers.json while stopped revokes all remembered owners. Its owner link/cookie has room-management rights; HTTP interception can expose those rights. Raw server-path references are forbidden remotely. Legacy loopback/SSH control remains optional via --local-control. See python-server/SECURITY.md.
