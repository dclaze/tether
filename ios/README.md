# tether for iOS

Open `Tether.xcodeproj` in Xcode and launch the Tether scheme on an iPhone or iPad simulator running iOS 17 or newer. The app is a WKWebView browser with search, navigation and a relay-backed common viewing session.

In Sharing settings, enter the HTTPS origin of a compatible Tether sharing relay. For development on the simulator, a local HTTP loopback relay is supported. Share prompts for consent before transmitting page snapshots. Copy or send the viewer URL using the iOS share sheet. Viewers join view-only and can request control. The host can grant or revoke each person's page-tap permission. Stop ends sharing; entering the background also ends it.

The GitHub workflow builds an unsigned simulator app and uploads a zipped simulator artifact. Device installation and TestFlight require an Apple development or distribution signing configuration. No hosted relay address is assumed by the app.
