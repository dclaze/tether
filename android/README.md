# Android browser preview

This early, debug-signed Android app opens HTTPS websites with the device's Android WebView. It is a build and navigation starting point, not a Chromium fork or the finished product. A user-enabled Android overlay draws Jolt procedurally using a Rust native animation core and Android graphics; no Jolt image asset is packaged. Tap Jolt to reopen the browser, drag to move, and hold and release to dismiss. Android's display-over-apps permission must be granted by the user. Agent connections and OpenUI are not implemented. This preview supports 64-bit ARM Android devices. Its application ID differs from the first browser preview so it can be installed alongside it; debug signing keys may differ between builds, so a later update of this preview may require removing an older one.

Builds require Rust with the `aarch64-linux-android` target and Android NDK 27.1.12297006. The Gradle build invokes `build-native.sh` to compile the procedural core. Runtime power and performance have not yet been measured on a physical phone.

The Android workflow builds a debug APK for changes on main and `android/**` branches. A pushed `android-preview-*` tag also creates a public prerelease containing the APK and its SHA-256 checksum. The workflow artifact is retained for 30 days. The preview is not an app-store release.
