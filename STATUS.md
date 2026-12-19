# Floating Jolt Android preview — verification in progress

2026-12-19: Doug accepted the design reference as good enough and asked for a fully native, generative floating character with moving wave lobes, live eyes and accelerometer response. On `android/live-jolt`, a Rust arm64 native core generates the body outline, gaze, blinking and grains; Android draws procedural vector/gradient and runtime-shader materials without Jolt image assets. A consent-based Android foreground overlay opens the browser on tap, drags, and dismisses on hold; the browser toolbar now applies system-bar and cutout insets. The preview has a separate package `chat.dclaze.tether.browser.jolt` so the first preview can remain installed. It is an early native approximation of the approved reference, not final approval of motion or a finished browser.

Local verification: native geometry tests confirm real silhouette deformation, deterministic still shape and cached math equivalence; API 35 emulator verified permission flow, visible address bar below status bar, overlay on Home and over Clock, drag, tap-to-browser, hold-to-dismiss, and changing rendered silhouette under synthetic accelerometer input. Screen off and Android's disabled-animation setting unregistered the sensor and resumed it when restored. Android can force-hide overlays in protected Settings screens; in that case the platform did not notify the overlay of hidden status and the sensor remained registered. Real phone rendering, battery/power profiling, and user approval of motion remain unverified. Agent connections, OpenUI, WebRTC, iOS and a full browser are not implemented. Next: run GitHub CI, publish and verify the exact installable APK, then collect Doug's review.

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
