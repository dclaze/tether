# tether for iOS

Open `Tether.xcodeproj` in Xcode and launch the Tether scheme on an iPhone or iPad simulator running iOS 17 or newer. The app is a WKWebView browser with search, navigation and a relay-backed common viewing session.

In Sharing settings, enter the HTTPS origin of a compatible Tether sharing relay. For development on the simulator, a local HTTP loopback relay is supported. Share prompts for consent before transmitting page snapshots. Copy or send the viewer URL using the iOS share sheet. Viewers join view-only and can request control. The host can grant or revoke each person's page control permission for taps, scrolls and focused-field typing. Password and recognizable sensitive fields are excluded from remote typing. Remote actions rely on a recent frame from the current page and viewport position. Stop ends sharing; entering the background also ends it.

Run `swift test --package-path ios` from the repository root to exercise the shared client's URL handling and authorization filtering. Optionally set `TETHER_TEST_RELAY` to a local relay origin to test the actual upload, join, grant, revoke and end flow against the running service.

The GitHub workflow builds an unsigned simulator app and uploads a zipped simulator artifact. Device installation and TestFlight require an Apple development or distribution signing configuration. No hosted relay address is assumed by the app.
