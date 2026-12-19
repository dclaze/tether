# Site Signal Relay

Version 0.2.0 implementation delivered on 2026-12-19. The [desktop extension](https://github.com/dclaze/site-signal-relay/releases/tag/v0.2.0) adds a local MCP bridge for unmodified sites. The original HTTP interface remains available for sites that integrate the relay directly.

Seven tests passed under Node 24.20.0. An independent stdio client discovered all five tools with no access before consent. Chromium ran the browser tests with a separate permission panel and synthetic HTML. Checks covered watch-only scope, hidden inputs, action review, denial, handback, stale requests, manual site changes, navigation, replay, expiry and revocation. Installed Chrome also rendered the [approval view](browser/approval.png) and honored a denial.

The MCPB manifest passed validation. The packaged server passed all three browser and MCP tests in a clean temporary directory. This test did not install the extension in a third-party desktop client. Clients need a compatible Node runtime and local Chrome. The current adapter is limited to visible top-level HTML controls. Platform-specific interfaces and embedded frames may need manual interaction.

## Website opt-in SDK (unpublished branch)

2026-12-19: Added same-origin authenticated `site-endpoint.mjs`, browser ESM `site.mjs`, dedicated session grants and durable action reservation/receipts (`signal_claims`). Safe version-based reload defers during dirty work, uses explicit enablement, and remembers a refresh attempt to avoid stale build loops. No grant token is delivered to the browser. Review is required unless a site explicitly allowlists an automatic handler. Existing HTTP and MCP entry points remain supported. All 15 tests passed on Node 24.20.0, including a real Chrome opt-in integration test with explicit observation, duplicate dispatch recovery, dirty-state defer, actual reload to a new build and revocation. New tests also cover scope, expiry, origin, review, concurrent polls, receipt replay, action crash and local stop aborting an asynchronous handler. Newly integrating pages need to be loaded once before the watcher can operate; an existing pre-SDK page cannot receive this capability by itself.
