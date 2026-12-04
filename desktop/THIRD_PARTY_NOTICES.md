# Third-party components

This file identifies bundled components. Exact-version upstream license/notice texts are included in `licenses/`, with download origins and SHA-256 values in `licenses/provenance.json`. The runtime's `legal` directory must also be retained. This file does not set or change LocalShare application's license.

| Component | Version | Upstream |
| --- | --- | --- |
| Kotlin standard library | 2.2.10 | https://github.com/JetBrains/kotlin |
| Kotlin coroutines | 1.10.2 | https://github.com/Kotlin/kotlinx.coroutines |
| NanoHTTPD | 2.3.1 | https://github.com/NanoHttpd/nanohttpd |
| JSON-java | 20260814 | https://github.com/stleary/JSON-java |
| ZXing core | 3.5.3 | https://github.com/zxing/zxing |
| JetBrains annotations | 23.0.0 | https://github.com/JetBrains/java-annotations |
| Eclipse Temurin/OpenJDK portable runtime | 25.0.5.1+2 for the prepared release | https://adoptium.net/ |

Temurin/OpenJDK contains GPLv2 with Classpath Exception and other component notices. See the bundled runtime's legal files and upstream source release corresponding to the exact runtime build. A runtime assembled by a user's local build script may use a different JDK vendor/version and its corresponding license terms.

For the supplied Temurin 25.0.5.1+2 runtime: [upstream binary release and build metadata](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2), [OpenJDK source at the matching tag](https://github.com/adoptium/jdk25u/tree/jdk-25.0.5.1%2B2), and [Temurin build scripts](https://github.com/adoptium/temurin-build). The runtime is trimmed with jlink; no OpenJDK source changes are made by LocalShare.

JUnit 4.13.2 and its transitive dependencies are development/test dependencies, not runtime components of the portable application. Gradle wrapper/distribution licensing applies to source builds.
