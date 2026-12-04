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

Python 3.11+ and pip for that interpreter are required for initial preparation. From python-server/, double-click start.cmd on Windows, or run `sh ./start.sh` on Debian. Without a graphical session, run `sh ./start.sh --headless` and use `python scripts/open_remote.py user@host REMOTE_PROJECT` on a graphical computer with OpenSSH. See [Python instructions](../python-server/README.md) for SSH, tests, pip prerequisites and troubleshooting.

Dependencies install into .deps with exact versions/hashes and environment validation; .venv is ignored. Windows CPython 3.12 x64 release wheels support offline setup. Other compatible platforms need initial PyPI access. Pip --target preserves Debian PEP 668 without system installs or --break-system-packages. A valid prepared installation works offline.

Use `python server.py --help` (Debian: python3). Optional --cert/--key require validated certificates; --port/--control-port default to 8080/8081. Keep private keys outside the repository. `python scripts/package.py` produces a deterministic clean ZIP and source export; source clones first need the matching wheelhouse from the release ZIP. Native Debian/SSH/other ABI execution remains unverified.

## Update / rollback

Stop sharing and back up/export required content before replacing versions. Native desktop 1.1.1 changes the icon and keeps the existing data format. Python uses a separate SQLite workspace; it does not automatically import native-host history. Android downgrades may require uninstalling and removing app-private history; preserve exports and the correct signing key before attempting a downgrade. Never clear originals as part of an update.
