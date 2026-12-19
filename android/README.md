# Android browser preview

This early, debug-signed Android app opens HTTPS websites with the device's Android WebView. It is a build and navigation starting point, not a Chromium fork or the finished product. Jolt, the cross-app companion, agent connections and OpenUI are not implemented here. Debug signing keys may differ between builds, so installing an update may require removing an earlier preview.

The Android workflow builds a debug APK for changes on main and `android/**` branches. A pushed `android-preview-*` tag also creates a public prerelease containing the APK and its SHA-256 checksum. The workflow artifact is retained for 30 days. The preview is not an app-store release.
