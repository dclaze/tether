# Tether viewer web app

This standalone viewer can be served from an HTTPS static origin after review. It includes the same rendezvous crypto implementation as the existing Tether relay. The web viewer pins the deployed AWS signaling origin, checks the distinct viewer role, uses a viewer-specific single-use capability and waits for host admission. It has no public session directory and receives only a direct WebRTC data channel after approval.

The host can share the private viewer invitation as pasted JSON or as a link fragment `#invite=<base64url-encoded-invitation-JSON>`. The fragment is removed from the address bar when loaded. The invitation is never included in a URL query, logging or analytics. An agent-control invitation is rejected.

Deploy the four static files `index.html`, `viewer.css`, `viewer.mjs` and `signal-crypto.mjs` together on HTTPS. Retain the restrictive CSP and no-referrer policy, and serve an HTTP Content-Security-Policy with `frame-ancestors 'none'` as well as `X-Content-Type-Options: nosniff` and `Cache-Control: no-store`. Do not add analytics, cross-origin assets or third-party scripts to the viewer. No deployment is performed by the test.

The synthetic hosted test runs with `node viewer-web/synthetic.test.mjs` (the repository's Playwright dependency and a Chromium executable). It creates a short-lived viewer-only test room, performs encrypted signaling, renders synthetic decision content in a 390×844 browser viewport, exercises view-only pings, explicit request/grant, a frame-bound decision tap, and revocation. It deletes the synthetic room afterward. Set `TETHER_NATIVE_VIEWER_INVITE` to a private nonexisting local path to test with the iOS app as the guest instead. That path receives the synthetic invitation for clipboard paste, then is deleted by the fixture.

Safari on a physical iPhone and an actual Android host are separate verification steps. No real viewer invitation is sent by this procedure.
