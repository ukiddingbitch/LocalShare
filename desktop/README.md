# LocalShare Desktop

Version 1.1.1. Windows: extract the release and run `LocalShare/LocalShare.exe`. Keep its app/runtime folders together; Java is included. Linux: extract and run `./LocalShare/localshare` in a graphical desktop. Native Linux execution remains unverified.

Select a private LAN interface and start sharing. Clients open the displayed address and use the PIN/QR invitation. The host can delete all items and disconnect clients; clients can delete only their own items. Removing original-file references never deletes the originals.

Default HTTP is unencrypted. Use a trusted private network and do not expose the service to the internet. Everyone paired can read the shared room. Keep runtime/dependency license notices when redistributing.

Source builds need JDK 17+; the packaging scripts need a full JDK 25. From this directory, run `gradlew.bat test portableLibs` or `gradlew.bat run` on Windows. Package with `powershell -NoProfile -File build.ps1 -Action Package`. On Linux use `sh build.sh build`, `sh build.sh run` or `sh build.sh package` with JAVA_HOME set.

In the complete repository, keep sibling `android/core` and `android/shared/web`. `export-source.ps1` produces a standalone source archive with a shared-core/web snapshot. Full repository instructions are in docs/BUILDING.md and SECURITY.md at the repository root.
