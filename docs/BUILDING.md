# Build

Commands below run from the repository root. First dependency resolution needs internet or a populated cache. Do not commit generated environments, SDK paths, data or signing material.

## Android

Use JDK 25 (required by the checked-in Gradle daemon configuration), Android SDK platform `android-37.0` and Build Tools 36.0.0. Open `android/` in Android Studio and let it configure the local SDK path, or set ANDROID_HOME.

```bat
cd android
gradlew.bat :core:test :app:lintDebug :app:assembleDebug :app:assembleRelease
```

On Linux/macOS use `sh ./gradlew`. Debug output: `app/build/outputs/apk/debug/app-debug.apk`. Release without supplied signing configuration: `app/build/outputs/apk/release/app-release-unsigned.apk`; it is not installable until signed. Production signing uses existing environment settings `LOCALSHARE_KEYSTORE`, `LOCALSHARE_STORE_PASSWORD`, `LOCALSHARE_KEY_ALIAS`, `LOCALSHARE_KEY_PASSWORD`. Generate/store no key in this repository. CI/debug builds do not establish the supplied evaluation APK's signing identity.

## Native desktop

JDK 17+ is required for compilation; use a full JDK 25 with jlink/jpackage for the supplied packaging scripts. The desktop consumes `android/core` and `android/shared/web`, so keep these sibling directories together.

```bat
cd desktop
gradlew.bat test portableLibs
gradlew.bat run
powershell -NoProfile -File build.ps1 -Action Package -JdkHome "C:\Path\To\JDK"
```

On a native graphical Linux system: `sh ./build.sh build`, `sh ./build.sh run`, or `JAVA_HOME=/path/to/jdk sh ./build.sh package`. Packaging writes a fresh directory under desktop/build/. Windows packages include a native EXE and runtime; Linux packages include a runtime and launcher but still need OS desktop/font libraries. No firewall/registry changes are made. Linux execution is not locally validated.

`desktop/export-source.ps1` produces a standalone source package with a core/web snapshot. Regenerate icons, if required, using `java tools/GenerateIcon.java artwork/ic_localshare.xml src/main/resources/icons` from desktop/. The icon geometry comes from the Android vector.

## Python server

Python 3.11+ and pip for initial .deps setup are required. From python-server/, run start.cmd on Windows or `sh ./start.sh` on Lubuntu/Debian. The server automatically selects an eligible private IP, starts sharing and prints one owner URL. Open the entire link on any browser computer; default operation needs no SSH/client Python/GUI. Open that link once; the verified browser is remembered automatically. Later use only the server IP/port or /manage/, including after restarts. Treat the first link as a temporary password, not a client invitation.

--bind selects a specific eligible local IP; --port defaults to 8080. No automatic interface failover occurs. --headless is optional; --local-control explicitly selects the advanced legacy loopback/SSH workflow on control-port 8081. Raw server-path references remain loopback-only. See [Python instructions](../python-server/README.md) for all options and tests.

Dependencies use hash-pinned local .deps, never .venv/system installation or --break-system-packages. Windows CPython 3.12 x64 release wheels support offline setup; other compatible platforms need initial PyPI access. `python scripts/package.py` produces deterministic release/source exports; source clones need the release wheelhouse first. Current native Linux/LAN execution remains unverified here.

## Update / rollback

Stop sharing and back up/export required content before replacing versions. Native desktop 1.1.1 changes the icon and keeps the existing data format. Python uses a separate SQLite workspace; it does not automatically import native-host history. Preserve its private data directory (including owner-browsers.json) across upgrades to retain history and remembered owner browsers. Never upload that runtime file to the repository/release. Android downgrades may require uninstalling and removing app-private history; preserve exports and the correct signing key before attempting a downgrade. Never clear originals as part of an update.
