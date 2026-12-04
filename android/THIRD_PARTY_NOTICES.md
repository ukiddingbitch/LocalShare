# Third-party notices

LocalShare's original code is MIT licensed. Its dependencies retain their own licenses. This is an attribution inventory, not a claim that dependencies were authored by LocalShare.

| Dependency | Use | License / upstream |
| --- | --- | --- |
| AndroidX Activity, Compose, Material 3, Core, Lifecycle | Native UI, lifecycle, system interoperability | [Apache 2.0](https://www.apache.org/licenses/LICENSE-2.0), [AndroidX](https://android.googlesource.com/platform/frameworks/support/) |
| Kotlin standard library and kotlinx.coroutines (transitive) | Language and structured concurrency | [Apache 2.0](https://github.com/JetBrains/kotlin/blob/master/license/LICENSE.txt) |
| NanoHTTPD 2.3.1 | Embedded HTTP core | BSD 3-Clause; see licenses/NanoHTTPD.txt and [upstream](https://github.com/NanoHttpd/nanohttpd) |
| ZXing core 3.5.3 | QR encoding | [Apache 2.0](https://github.com/zxing/zxing/blob/master/LICENSE) |
| JUnit 4.13.2, AndroidX Test, UIAutomator | Test only | EPL 1.0 / Apache 2.0; upstream artifact notices |
| JSON-java 20260814 | JVM test implementation of Android's JSON API | [Public domain](https://github.com/stleary/JSON-java/blob/master/LICENSE) |
| Playwright | Optional browser tests only; not in the APK | [Apache 2.0](https://github.com/microsoft/playwright/blob/main/LICENSE) |

No third-party web framework, icon font, CDN asset or downloaded illustration is included in the browser UI. Dependency-provided runtime license resources are retained except the redundant META-INF/AL2.0 and LGPL2.1 text resources excluded during packaging; a common Apache 2.0 license copy is provided in licenses/Apache-2.0.txt.
