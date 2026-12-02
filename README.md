# LocalShare

A small native Android app that turns your phone into a shared space for a computer's browser. Share text, links, original images and arbitrary files in either direction over Wi-Fi or your phone's hotspot. No account, cloud, desktop installation, advertisements or runtime internet access.

## Use it

1. Install the debug APK or build the project in Android Studio.
2. Connect your phone and computer to the same Wi-Fi network, or connect the computer to your phone's hotspot.
3. Open LocalShare and tap **Start server**. Allow notifications and nearby/local network access when requested.
4. Open the displayed `http://PHONE_IP:8080` address in a modern browser. Enter the phone's temporary pairing code. A QR code also opens the address and pairs with a random token.
5. Add content on either device. You can also choose LocalShare from Android's system Share menu.
6. Tap **Stop server** in the app or notification when finished. This disconnects clients and invalidates their sessions.

The server is off until you start it. History stays in private app storage across restarts. Deleting history removes LocalShare's copies, not the originals you selected. Use **Save** on Android to export a received file through the system document picker. Paired browsers can read and delete the shared history; pair only devices you trust.

## What is included

- Kotlin, Jetpack Compose and a foreground connected-device service; Android 8.0/API 26 minimum, Android 16/API 36 target, API 37 compile SDK.
- Android `ACTION_SEND` and `ACTION_SEND_MULTIPLE`, the system file picker, manual clipboard paste, sampled image previews, open/export and persistent deletable history.
- A self-contained English HTML/CSS/JavaScript interface with responsive light/dark themes, drag and drop, file selection, Ctrl+V text/images, text copy fallbacks, image previews, downloads and streamed ZIP export of up to 100 selected files.
- Raw binary uploads and streamed downloads using 64 KiB buffers. Original bytes are preserved. HTTP Range supports resuming downloads through compatible download managers.
- Live SSE updates, automatic reconnect, progress, speed, cancellation, phone-side device revocation and cleanup of interrupted uploads.
- Ten JVM integration tests, Android device smoke tests, a browser smoke test, Gradle wrapper, debug/release configuration, GitHub Actions and project documentation.

## Security and clipboard reality

**Pairing authenticates devices. HTTP does not encrypt traffic.** A device able to observe or modify your local network traffic can capture content and sessions. Use a trusted private network or your phone's WPA-protected hotspot. Do not configure internet port forwarding. The app does not open router ports, use UPnP, contact a discovery service or install certificates.

An ordinary LAN HTTP origin is not a secure browser context. Clipboard API text/image access may therefore be unavailable. LocalShare tries text copy on a user click with `execCommand('copy')`, then offers selectable text for Ctrl+C/⌘C if that also fails. Native paste events support Ctrl+V without programmatic clipboard reading. Image copy is only attempted when supported in a secure context; otherwise download the original or use the browser's image context menu. On macOS use ⌘V. Browser policy still applies.

Automatic trusted local HTTPS cannot be provided universally without certificate trust setup, a controlled domain/certificate, or another installed component. A self-signed certificate would add warnings and would not reliably unlock clipboard APIs. It is intentionally not enabled. See [architecture and research](docs/ARCHITECTURE.md) and [security boundaries](SECURITY.md).

## Build

Use Android Studio with JDK 17 or newer, Android SDK Platform `android-37.0`, Build Tools 36.0.0, and a network connection for the first dependency download. The implementation uses AGP 9.4.1, Gradle 9.6.0 and AGP's built-in Kotlin support with Compose compiler plugin 2.2.10. JDK 25 from the installed Android Studio was used locally. Runtime sharing is entirely offline.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

On Windows use `gradlew.bat`. Set `ANDROID_HOME` or let Android Studio create the ignored `local.properties`. Build outputs:

```text
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release-unsigned.apk
```

The debug APK is signed with the standard local Android debug key and is installable. An unsigned release is not installable until signed. For a production release set these environment variables before `assembleRelease`:

```text
LOCALSHARE_KEYSTORE=/absolute/path/to/your-release.jks
LOCALSHARE_STORE_PASSWORD=...
LOCALSHARE_KEY_ALIAS=...
LOCALSHARE_KEY_PASSWORD=...
```

No production key is generated, embedded or committed. Keep your signing key and passwords outside the repository. Release builds enable R8 and resource shrinking. All dependencies are pinned; changing them should be followed by the same checks.

The delivered `LocalShare-1.0.0-preview.apk` is the optimized release variant signed with the local Android debug key for evaluation. It is installable, but it does not establish a production signing identity. The separate debug and unsigned-release APKs are also provided. Use your own release key before public production distribution.

With an emulator or device attached:

```sh
./gradlew connectedDebugAndroidTest
```

Device tests exercise system share intents, rotation and a screen-off foreground HTTP request. The test starts this app's server and adds synthetic fixture content; use a test device. Native and signed-release browser checks passed on Android 16 and Android 17 emulators. Browser test instructions are in [tools/README.md](tools/README.md). See [DEVELOPMENT_STATE.md](DEVELOPMENT_STATE.md) for measured outcomes and remaining physical-device coverage.

## Practical limits

- Up to 8 paired clients, 8 simultaneous event streams, 24 HTTP workers, 3 simultaneous uploads and 2 streamed archives. Browser uploads are queued one at a time per tab.
- Individual files: up to 10 GiB, subject to available phone storage. History: 1,000 items, 1 MiB per text and 8 MiB total text. The app reserves 16 MiB when accepting known-length files. Storage errors fail the transfer and remove its partial copy.
- Pairing codes/tokens expire after 5 minutes. Sessions expire after 12 hours or immediately when revoked/stopped. Pairing is rate-limited to 10 attempts per minute globally.
- Files are copied into private storage so temporary Android URI grants may safely expire. There is no transcoding and no Base64 binary transport.
- Failed uploads are discarded and can be retried; uploads are not resumable. Existing download managers can request `Range: bytes=OFFSET-`. No silent transfer retry creates duplicate items.
- If the phone's IP changes, reopen the new displayed address or rescan the QR code. A page at the old IP cannot discover the new address without additional discovery infrastructure.
- The service holds a partial wake lock only while running to support screen-off serving. This has a battery cost; stop the server when done. Doze and manufacturer power policies can still restrict networking. There is no background auto-start or reboot receiver.
- Guest Wi-Fi/client isolation, corporate firewalls and unsupported publicly routed LAN addresses can prevent access. Only private/link-local/loopback peers and literal local IPv4 Host headers are admitted. Common Android `tun*` VPN and `rmnet*` cellular interfaces are filtered from address display; other private overlay interfaces may appear. This address gate does not prove physical LAN membership. IPv6-only LANs are not advertised in this version.

## Repository

`app/src/main/java/dev/localshare/core` contains the platform-independent storage, pairing and server. Android lifecycle and UI live one directory above. `app/src/main/assets/web` contains all browser assets. No browser build step or external runtime assets are needed.

Project code is MIT licensed; third-party licenses remain applicable. See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
