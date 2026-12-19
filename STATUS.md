# Floating Jolt Android preview — delivered for review

2026-12-19: [Install the Android ARM64 preview](https://github.com/dclaze/tether/releases/download/android-preview-20261219-3/tether-browser-preview.apk). The APK was built by GitHub Actions run `50544381915` from `4ea5f98c3b9af8f36e88698e0beef495df6f628d`, tag `android-preview-20261219-3`; its anonymous download and CI artifact both match SHA-256 `bc090b2d7dc4dc562a95f05d0f7b0f3da9bcf32d9300be77a725989fce09b8f6`. Package `chat.dclaze.tether.browser.jolt`, version `0.2.0-jolt-preview`, Android 8+ on 64-bit ARM; it installs alongside the first preview. This is a debug-signed preview, and future debug keys may differ.

Doug accepted the visual reference and requested a fully native generative character, real moving wave lobes, live eyes and efficient accelerometer use. This APK contains Rust-generated geometry and Android procedural drawing/shading with no character image assets. The floating companion requires Android's display-over-apps permission; it can be dragged, tapped to open the browser or held and released to dismiss. The browser toolbar applies system bar and cutout insets. Jolt runs in a separate process so the browser process can be reclaimed while it remains visible.

The exact downloaded APK installed and launched on an API 35 emulator, and rendered Jolt over its home screen after a synthetic overlay grant. An earlier equivalent local build exercised the user consent screen, showed Jolt over Clock, verified drag, tap-to-browser, hold-to-dismiss and sensor-driven rendered silhouette changes. Rust tests covered deformation and optimized-math correctness. Screen off and disabled-animation settings unregistered the accelerometer listener, with registration resuming on wake/re-enable. Emulator-only Jolt process PSS was about 28 MB with zero WebViews after reclaiming the browser process. Android force-hid the overlay in protected Settings; the sensor remained registered there because no visibility callback was observed. No physical phone installation, rendering, battery measurement or user approval of animation has been observed. Agent connectivity, OpenUI, WebRTC, iOS, and a full browser remain outstanding.

Next: Doug installs and reviews the native animation; incorporate his feedback, measure on a real phone and pursue further rendering/performance work. Keep Radio Club and tether pairing under their existing owner.

---

# Android browser preview — APK pipeline delivered

2026-12-19: GitHub Actions built and published the [debug APK](https://github.com/dclaze/tether/releases/download/android-preview-20261219-1/tether-browser-preview.apk) from commit `d8d058ab810ba10372a8bf1b722a0edf90e9ce80`, run `50539030506`, tag `android-preview-20261219-1`. Anonymous release download matched the workflow artifact SHA-256 `4491f6aa9855268c63da9d4225787788038d88fc73a2fbe4f994dba1fa4b7fda`; package `chat.dclaze.tether.browser.preview`, version `0.1.0-preview`, Android 8+. The exact downloaded APK installed and launched on an API 35 emulator; the preceding local build loaded Example Domain in the emulator accessibility tree. The ATD emulator screenshot was black; visual rendering and physical-phone installation remain unverified.

This is a minimal system-WebView navigation preview, not a Chromium fork or the finished browser. Jolt, floating, OpenUI, agent connectivity and real-device proof remain outstanding. Debug signing is per build; a future build with a different signing key may require uninstalling this preview. Immediate next: review/approve Jolt's procedural character and continue the browser/agent integration under a single designated owner.

---

# tether

Version 0.2.0 implementation delivered on 2026-12-19. The [desktop extension](https://github.com/dclaze/tether/releases/tag/v0.2.0) adds a local MCP bridge for unmodified sites. The original HTTP interface remains available for sites that integrate the relay directly.

Seven tests passed under Node 24.20.0. An independent stdio client discovered all five tools with no access before consent. Chromium ran the browser tests with a separate permission panel and synthetic HTML. Checks covered watch-only scope, hidden inputs, action review, denial, handback, stale requests, manual site changes, navigation, replay, expiry and revocation. Installed Chrome also rendered the [approval view](browser/approval.png) and honored a denial.

The MCPB manifest passed validation. The packaged server passed all three browser and MCP tests in a clean temporary directory. This test did not install the extension in a third-party desktop client. Clients need a compatible Node runtime and local Chrome. The current adapter is limited to visible top-level HTML controls. Platform-specific interfaces and embedded frames may need manual interaction.

## Website opt-in SDK

2026-12-19: Added same-origin authenticated `site-endpoint.mjs`, browser ESM `site.mjs`, dedicated session grants and durable action reservation/receipts (`signal_claims`). Safe version-based reload defers during dirty work, uses explicit enablement, and remembers a refresh attempt to avoid stale build loops. No grant token is delivered to the browser. Review is required unless a site explicitly allowlists an automatic handler. Existing HTTP and MCP entry points remain supported. All 15 tests passed on Node 24.20.0, including a real Chrome opt-in integration test with explicit observation, duplicate dispatch recovery, dirty-state defer, actual reload to a new build and revocation. New tests also cover scope, expiry, origin, review, concurrent polls, receipt replay, action crash and local stop aborting an asynchronous handler. Newly integrating pages need to be loaded once before the watcher can operate; an existing pre-SDK page cannot receive this capability by itself.

## Approval-link pairing (unpublished branch)

2026-12-19: Added one-use authenticated owner approval, PKCE S256 client binding, RFC 9449 DPoP ES256 sender constraints, atomic grant issuance/revocation, scope narrowing, proof replay protection, and the site-first copy-link flow. Uses `jose` 6.3.1 and native WebCrypto, with additive D1/SQLite schema. Trust labels derive exclusively from host authentication; exact model/conversation attestation requires a provider assertion and is not implied by key possession. The existing module and desktop bundle identifiers remain compatible. All 19 tests passed on Node 24.20.0, including the existing real Chrome suite and four focused adversarial pairing tests (migration preservation, identity and scope, expiry, concurrent redemption, revocation, and DPoP proof/credential replay resistance). Deployment/publishing are pending.

## Permission card SDK (isolated branch)

2026-12-19: Added optional dependency-free browser permission card with request code, verified requester identity, resource, exact rights, host-provided explanatory right labels, expiry and conversation verification note. Host-overridable CSS variables and exposed shadow parts support per-site theming. Explicit native button decisions emit events only, with busy/nonpending/expired controls for presentation. No network operations or grant issuance occur in the card. All 20 relay tests passed under Node 24.22.3, including a Chromium test for default layout at 320px, isolated custom styling, text-only rendering of hostile input, disabled decisions, keyboard approval and pointer denial. A separate mobile-sized screenshot was visually reviewed using synthetic sample data. Ready for host integration from this branch. Publishing and deployment remain pending.
