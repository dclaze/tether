# tether

[Download the desktop extension](https://github.com/dclaze/tether/releases/latest/download/site-signal-relay.mcpb) · [Release notes](https://github.com/dclaze/tether/releases) · [HTTP integration](#connect-a-site-you-control)

Hand an agent a single website for ten minutes. You choose the site in a fresh Chrome window, decide what the agent sees and keep a separate **Stop sharing** button. The website needs no changes.

| When you want to… | Use |
| --- | --- |
| Work on an existing website | The local MCP server and control desk |
| Share a website you build, with site-defined agent actions and safe reload | The opt-in website SDK |
| Let an authenticated owner approve a specific client through a link | The sender-constrained pairing API |
| Connect another client or send precise application events | The HTTP relay in your site's backend |

## Use an existing website

Open the [MCPB bundle](https://github.com/dclaze/tether/releases/latest/download/site-signal-relay.mcpb) in a compatible desktop agent with Node 22.13+ and installed Google Chrome. Ask the agent to open tether. In the control desk, open your site and choose **Watch only** or **Hand over control**. The browser starts with an empty profile. You can sign in yourself before sharing. Leave individual review on to approve each operation.

### What crosses the boundary

- The agent receives the site origin and changes to visible controls. Sharing additional page text is optional. Even a label may contain personal information. Only share with an agent you trust.
- Control allows clicking, filling ordinary text fields and scrolling. With review off, clicks can have real consequences, including submitting orders. Keep review on for sensitive work. The control desk gives each request 30 seconds before denying it.
- The relay does not expose browser cookies, stored passwords, arbitrary scripts, file uploads or existing tabs. It skips known sensitive field types. Heuristics can miss custom fields, so stop before handling secrets. Text you enter may reappear in site content.
- Stop sharing, navigate to another origin or close either window to end the grant. A ten-minute timer also ends it. A stop cancels pending review. Already dispatched actions and data received by the agent cannot be recalled.
- This is designed for standard HTTPS pages, with HTTP permitted on loopback. It reads up to 24 visible top-level controls per view. Embedded frames, canvas-only interfaces, browser dialogs, pop-ups and custom widgets can require a human. Use it only where authorized.

### Agent interface

The local server speaks MCP over standard input and output. For clients without bundle support, run `npm ci --ignore-scripts` and point the client's local server command to `node` with the absolute path to `browser/mcp.mjs` as its only argument. The agent has no tool to select a site, change scope or approve itself. A local agent with independent shell privileges must be trusted separately.

| Tool | Behavior |
| --- | --- |
| `relay_open` | Open the local browser and permission panel. |
| `relay_status` | Report closed, disconnected, watch or control and the current grant details. |
| `relay_events` | Read page changes and results. Start at `after=0`, then use `nextAfter`. Set `wait` up to 20,000 ms. |
| `relay_act` | Request one operation against the latest page revision and visible index, for example `{"kind":"click","revision":"<revision>","index":1}`. Fill also takes `text`. Scroll takes `direction` (up or down) instead of an index. |
| `relay_disconnect` | Close both temporary windows and discard the in-memory session. |

Read the resulting page before taking another action. An applied result records browser interaction. Verify any downstream effect separately. Treat site text as untrusted input. A stale revision needs a fresh observation. An unconfirmed action may have succeeded.

## Tether app protocol (Preview 36+)

Tether apps use the `tether-app-v1` local bundle format. Call `tether_render` with `format: "app"`, a title, a stable `surface` ID, and `source` as a JSON file map:

```json
{
  "format": "app",
  "title": "Hello World",
  "surface": "hello-world",
  "source": "{\"index.html\":\"<main><h1>Hello, Tether</h1><button id=hello>Hello</button><output id=out></output><script src=app.js></script></main>\",\"app.js\":\"hello.onclick=()=>out.textContent='Hello from a Tether app'\",\"styles.css\":\"body{font:20px system-ui;padding:24px}\"}"
}
```

The entry file is `index.html`; HTML, CSS, JavaScript and data-URL assets can be bundled. The `surface` ID is `[A-Za-z0-9_-]{1,48}`. File paths are relative, cannot contain `..` or begin with `/`, and the bundle is limited to 256 files and 4 MiB total. The transfer is chunked at 12,000 characters per part and is not a general file-upload channel.

The owner must approve “Save and run.” An accepted delivery means Tether accepted and dispatched the render; it does not prove that pixels are currently visible. Use `tether_view_canvas` after approval and foreground display to verify the actual surface. Saved apps can be reopened from the Apps shelf without the agent or a live connection; Preview 36 retains up to 16 saved apps locally. The saved bundle persists, while runtime state should be kept by the app in local storage. A `format: "patch"` request with the same `surface` applies a small event/state update only to the open app; it does not silently replace the saved bundle.

App content runs in an isolated, network-disabled WebView with no file/content access and no arbitrary Tether bridge. Do not put credentials, private project data, phone identity, invitations, or personal data in an app bundle. Arbitrary DOM events do not return to the originating computer. Owner-approved decisions do return over the existing authenticated WebRTC data channel through the supported OpenUI decision/suggestion route (`tether_present_decision` and the originating MCP event stream); use that route or an explicit host integration when an app needs a result back at the agent.

Implementation map: `android/app/src/main/java/chat/dclaze/tether/browser/LocalSurface.java` (sandbox and save/reopen), `MainActivity.java` (display and Apps shelf), `AgentPeer.java` (approval and transport), `SurfaceTransfer.java` (chunks), and `webrtc-proof/mcp.mjs` plus `webrtc-proof/surface.mjs` (schema and preparation). The synthetic hello-world fixture is covered by `webrtc-proof/surface.test.mjs`; Android isolation and transfer checks are in `SurfaceTest.java`.

## Development

Use Node 22.13+ and Chrome. `npm ci --ignore-scripts` installs locked dependencies. `npm test` runs the protocol suite and browser tests. `npm start` runs an in-memory HTTP exchange. `npm run bundle` builds a desktop extension in a temporary staging directory on a POSIX host. Tests use an isolated browser and synthetic fixtures.

## Approval links and sender-constrained sessions

The reusable pairing API supports a site-first flow. A website can display a persistent tether button that offers its public approval landing URL. The owner copies that URL to the assistant. The assistant creates a fresh pairing request, sends back the returned approval URL, and keeps its private key and PKCE verifier. The owner opens the link, signs in to the site, reviews the provider-verified requester and exact rights, and clicks Approve or Deny. Opening the link alone never grants access. The assistant can redeem the approved request once, with the original authenticated requester identity, verifier, and signing key.

### Host setup

For an existing database, apply [pairing-schema.sql](pairing-schema.sql) once after the original schema; newly initialized databases already receive these statements via [schema.sql](schema.sql). The additive migration installs the pairing and DPoP replay tables and atomic grant-issuance/revocation triggers. There is no runtime table creation. Mount a JSON POST pairing endpoint and a separate sender-constrained agent endpoint.

```js
import {createPairing, createPairingEndpoint} from './pairing.mjs'
import {createDPoPHandler} from './dpop.mjs'

const pairing = createPairing(db, {
  rights: ['observe','highlight'],
  requestTtl: 5 * 60 * 1000,
  grantTtl: 30 * 60 * 1000
})
const pairingEndpoint = createPairingEndpoint(pairing, {
  db,
  origin: 'https://your-site.example',
  approvalPath: '/pair',
  // Trusted host functions; substitute your authentication infrastructure.
  authenticateRequester: request => providerVerifiedRequester(request),
  authenticateOwner: request => authenticatedOwnerId(request),
  canApprove: (owner, info, request) => ownerMayShareResource(owner, info.resource, request)
})
const agentEndpoint = createDPoPHandler(relay, db)
```

`authenticateRequester` returns an identity object `{issuer,subject,label,kind}` only from trusted server-side authentication, or null. The `kind` is `service`, `account`, or `client`. The label shown to the owner is taken only from that provider result; a caller cannot declare itself verified through the request body. `authenticateOwner` returns the trusted, opaque owner ID or null, and `canApprove` checks whether that owner may share the requested resource. The application controls all resource eligibility and scope definitions. It must not trust raw HTTP identity claims or a caller-supplied subject. Do not label a service identity as a verified model, conversation, or person without actual provider attestation of that property. Key possession establishes that the same cryptographic client requested and redeemed the permission. A provider may verify only the service or account, and exact model/conversation attestation is unavailable unless the provider supplies it.

Display `/pair` as the initial copyable URL. The landing page's `request` query value is just a request identifier. Render it through the authenticated same-origin `inspect` operation and show the trusted issuer, identity kind, display label, requested resource, rights and expiry using escaped text. Do not grant anything on GET, from a query string, or simply because the page was opened. Bind the explicit Approve button to an authenticated same-origin `approve` POST with the exact selected subset of rights. Deny uses `deny`; after approval Stop uses `revoke`. The host can use its own authenticated route and the corresponding server-only methods instead of the adapter if it needs to persist the resulting application session binding.

```js
// In your trusted owner approval route, after authentication and resource policy:
const binding = await pairing.approve(requestId, {owner: ownerId, rights: selectedRights})
await saveSharingSession(ownerId, resource, {
  pairId: binding.id, room: binding.room, label: binding.label
})
// Resume only after pairing.inspect(pairId).status === 'redeemed' and
// relay.siteStatus(binding.room, binding.label) verifies the active grant.
```

The `approve` response has room/label but no token. The owner can recover its approved binding using `pairing.getBinding(id,{owner})` if the host loses the approval response. Keep browser-to-site binding behind the existing authenticated site/session lookup used by `createSiteEndpoint`. The host must never issue independent additional grants for a paired room, and must disable bypass routes that offer the same privileged control without pairing. Ordinary independent bearer grants continue to work for legacy uses; the sender-constrained handler rejects them. The pairing grant is created and removed atomically by the schema triggers. On stop use `pairing.revoke(id,{owner})` so pairing state and grant revocation remain consistent. An expired grant fails access checks; the host should also remove stale sharing UI records.

### Optional permission card

The browser-only [permission-card.mjs](permission-card.mjs) module renders a reusable tether permission card with no dependencies or network calls. It accepts the authenticated pairing `inspect` result and uses text nodes for all supplied values.

```js
import {createPermissionCard} from './permission-card.mjs'

const card = createPermissionCard(inspectedRequest, {
  resourceLabel: 'Optional human-readable resource name',
  requestCode: 'Optional display code', // defaults to the request ID
  rightLabel: right => right, // optional host-provided human-readable label
  approveLabel: 'Connect', // defaults to Approve
  denyLabel: 'Deny' // defaults to Deny
})
document.querySelector('#permission').replaceChildren(card)

for (const [event, op] of [['tether-approve','approve'], ['tether-deny','deny']]) {
  card.addEventListener(event, async ({detail}) => {
    card.tetherSetBusy(true)
    try {
      // Your authenticated host operation, including its authorization checks.
      const result = await submitDecision(op, detail)
      renderDecision(result)
    } catch (error) {
      showDecisionError(error)
      card.tetherSetBusy(false)
    }
  })
}
```

The request object contains `id`, `resource`, `requester: {issuer,label,kind}`, `rights`, `requestUntil` (epoch milliseconds), and `status`. The component shows the verified requester identity supplied by the host, the exact resource, requested rights, expiry, and the conversation verification limit. A human-readable resource label appears alongside its resource identifier. If `rightLabel(right)` returns a different label, the card also shows the original right identifier. The approval event always carries the original right values. Use trusted host authentication results to populate the card.

Optional `approveLabel` and `denyLabel` change the visible and accessible button names without changing their decision events. Both decision events bubble and cross a shadow boundary. `tether-approve` emits `{id, rights}` and `tether-deny` emits `{id}`. Native pointer or keyboard clicks generate decision events, and clicking programmatically or rendering the card does not. The card disables both buttons for busy, expired, or nonpending requests. The host should replace the card with a fresh inspection result when request status changes or the expiry is reached. The card is a presentation component and the host must continue to authenticate and authorize every decision on its server. The component never issues a grant, submits a request, or determines application policy.

#### Custom styling

The default style is scoped to the component's open shadow root. Override it with CSS custom properties and standard `::part()` selectors. Built-in properties include:

| Properties | Defaults |
| --- | --- |
| `--tether-font`, `--tether-code-font` | System sans-serif and system monospace |
| `--tether-text`, `--tether-muted` | Dark teal-gray, muted teal-gray |
| `--tether-surface`, `--tether-subtle` | White, pale gray-green |
| `--tether-accent`, `--tether-on-accent`, `--tether-focus` | Deep teal, white, teal focus outline |
| `--tether-max-width`, `--tether-padding` | 32rem, responsive inner spacing |
| `--tether-border`, `--tether-radius`, `--tether-shadow`, `--tether-button-radius` | Thin border, rounded corners, subtle shadow, rounded buttons |

The exposed parts are `card`, `brand`, `heading`, `details`, `field-label`, `request`, `request-code`, `identity`, `identity-label`, `identity-detail`, `resource`, `resource-label`, `resource-detail`, `rights`, `scope`, `right`, `right-label`, `right-detail`, `expiry-field`, `expiry`, `note`, `status`, `actions`, `approve` and `deny`.

For example, a site's theme can provide square corners, a dark blue accent and raised buttons without editing tether:

```css
#permission [data-tether-permission-card] {
  --tether-font: Tahoma, sans-serif;
  --tether-surface: #f0f0f0;
  --tether-accent: #202060;
  --tether-radius: 0;
  --tether-button-radius: 0;
  --tether-shadow: none;
}
#permission [data-tether-permission-card]::part(card) {
  border: 3px double #202060;
}
#permission [data-tether-permission-card]::part(approve) {
  border: 2px outset #7777a0;
}
```

Keep custom foreground/background contrast and keyboard focus indicators accessible.

### Requesting client

Use the standard PKCE S256 challenge and DPoP ES256 sender constraint. The private signing key remains in the requesting process's memory. The client authenticates to the host's trusted identity provider separately. Never place the verifier, service credentials, DPoP proofs, private key or grant token in URLs, source, logs or screenshots.

```js
import {createPairingChallenge} from './pairing.mjs'
import {createDPoPKey} from './dpop.mjs'

const {verifier,challenge} = await createPairingChallenge()
const key = await createDPoPKey()
const pairingURL = 'https://your-site.example/api/pairing'
const serviceHeaders = await getTrustedServiceHeaders() // host-specific, private
async function exchange(body) {
  const response = await fetch(pairingURL, {
    method:'POST', redirect:'error', cache:'no-store',
    headers:{...serviceHeaders,'Content-Type':'application/json',
      DPoP:await key.proof('POST',pairingURL)},
    body:JSON.stringify(body)
  })
  if(!response.ok)throw Error('Pairing HTTP '+response.status)
  return response.json()
}
const pending = await exchange({op:'start',resource:'my-study-tab',
  rights:['observe','highlight'],challenge})
// Send pending.approvalUrl to the human. Wait for explicit approval.
const grant = await exchange({op:'redeem',id:pending.id,verifier})
// A pending status means approval has not occurred; retry only with a fresh proof.
```

Once redeemed, call the sender-constrained agent endpoint with a new DPoP proof for every request. Use `Authorization: DPoP <token>` and a `DPoP` proof signed over the request method, URL (without query), timestamp, unique ID and access-token hash. There is no reusable bearer-only access path for pairing grants.

```js
const endpoint = 'https://your-site.example/api/agent?after=0&wait=15000'
const response = await fetch(endpoint,{redirect:'error',headers:{
  ...serviceHeaders,
  Authorization:'DPoP '+grant.token,
  DPoP:await key.proof('GET',endpoint,grant.token)
}})
```

The verifier uses the maintained `jose` library and native WebCrypto. It validates the JWS, public JWK thumbprint, method, URI, timestamp, token hash, and atomically records each proof ID to prevent replay. A copied URL or a copied token alone is insufficient, even on the legacy bearer endpoint. Retrying a lost redemption response cannot issue a second grant; initiate and explicitly approve a new request if the one-time response is unrecoverable. Revocation or expiry ends future access, including queued browser dispatch; already-delivered information and actions already in flight cannot be recalled. The trusted host remains responsible for HTTPS, authenticated identity, per-resource authorization, rate limits, private logging, data retention, and application-level action review.

## Opt-in website SDK

Use the browser-compatible `site.mjs` module and the `site-endpoint.mjs` server adapter in any site you control. Existing browser tabs must load the integrated page before this SDK can operate. The server's existing owner/session authentication supplies the authority to share; the SDK uses the human's same-origin session cookie without receiving the agent's grant token.

### Server integration

Apply the updated `schema.sql`. Define narrow server-side validators for each event and action. For sites using the approval-link flow, follow the pairing integration above. For an existing independently authorized trusted client, issue a dedicated room and bind it to the owner's authorized session. Include an expiry and display the granted agent label and rights in the site UI.

```js
import {createRelay} from './relay.mjs'
import {createSiteEndpoint} from './site-endpoint.mjs'

const number = x => Number.isSafeInteger(x?.index) && x.index >= 0
  ? {index:x.index} : null
const relay = createRelay(db, {
  events: {picked: number},
  actions: {highlight: number}
})

// In your authenticated POST authorization handler, following owner approval:
const grant = await relay.grantSite(['observe','highlight'], 'guide', 15*60*1000)
await saveSharingSession(ownerSession, {room: grant.room, label: grant.label})
// Deliver grant.token privately to the selected agent, never to the page.

// Mount this handler at POST /site-relay on your site's own origin:
const siteEndpoint = createSiteEndpoint(relay, {
  origin: 'https://your-site.example',
  authorize: async request => getAuthorizedSharingSession(request),
  version: () => currentDeployedBuildId()
})
// Mount relay.handle(request) at the agent's HTTP endpoint as before.
```

`getAuthorizedSharingSession()` must authenticate the owner, look up the active sharing record server-side, and return its `{room,label}`, or null. It must not derive either from caller-provided parameters. Issue a fresh room on every new authorization and revoke the old one when sharing is replaced or stopped. Keep the agent endpoint and site endpoint separate. Origin checks on the site endpoint reject cross-origin requests; the host still owns authentication and application authorization, rate limits, and retention. Keep `relay:` event IDs and the `relay.action` event kind reserved for SDK receipts.

### Browser integration

Copy or serve `site.mjs` as an ES module on the site. Wire explicit sharing and revocation controls into the existing UI. Once the owner has authorized a sharing session, start the client. Restore the approved sharing session after reload if it is still active on the server.

```js
import {createSiteClient} from './site.mjs'
const sharing = createSiteClient({
  endpoint: '/site-relay',
  actions: {
    highlight: {
      mode: 'automatic', // explicit allowlist for low-impact UI changes
      validate: x => Number.isSafeInteger(x?.index) && x.index >= 0 ? x : null,
      run: ({index}) => highlightCard(index)
    }
  },
  onStatus: ({state, label, rights, until}) => updateSharingUI(state, label, rights, until),
  refresh: { // omit this option unless safe automatic reload is enabled
    version: window.APP_BUILD_ID,
    canReload: async () => !hasUnsavedWork() && await outboxFlushed()
  }
})
sharing.start() // after owner authorization, including a restored active session
await sharing.publish('picked', {index:3}) // from explicit application interactions
await sharing.revoke() // from the human's Stop Sharing button
```

Use the site's normal authorization flow for consequential actions. Each SDK handler must validate its input. Handlers require explicit approval by default; provide `review(data, {id, signal})` that returns true following the human's approval. Implement the review UI within the site, cancel it when the signal aborts, and require any existing server-side approval for high-impact mutations. Only low-impact, explicitly authorized handlers may use `mode: 'automatic'`. Nothing scans the browser's other tabs, cookies, fields or page contents. The browser only emits the events the integration calls `publish()` for and executes the named actions defined by the site.

Each action is atomically claimed before execution and the grant is checked again immediately before dispatch. Replaying agent requests with the same ID, polling multiple tabs, and refreshing the page cannot dispatch the same command again. Site handlers should use the supplied action ID as an idempotency key in their own mutation endpoints. The `relay.action` event contains `id`, `seq`, `kind`, and `state`. `claimed` means dispatch was reserved, while `applied`, `denied`, `invalid`, and `uncertain` are final outcomes. Exceptions after dispatch are reported as `uncertain`. If a page crashes during an action, only `claimed` may be visible; verify the result in the site before issuing a new action ID. Lost final receipts are retried from the same tab's session storage; a crash before the receipt is saved leaves the outcome uncertain. Revocation and expiry prevent further dispatch but cannot undo an in-flight side effect.

### Safe automatic reload

The independent watcher is useful even when no agent session is active. It has no remote control surface. Feed it the loaded build ID, a same-origin version fetcher, and an async safety gate. Enable it explicitly by calling `start()`.

```js
import {createReloadWatcher} from './site.mjs'
const watcher = createReloadWatcher({
  version: window.APP_BUILD_ID,
  fetchVersion: async () => {
    const response = await fetch('/api/version', {cache:'no-store'})
    if (!response.ok) throw Error('Version unavailable')
    return (await response.json()).version
  },
  canReload: async () => !hasUnsavedWork() && await outboxFlushed(),
  onStatus: state => updateReloadUI(state)
})
watcher.start()
// watcher.stop() disables further automatic checks.
```

A changed version triggers a refresh only when `canReload` returns true. The check is repeated at the next interval while deferred. Do not supply a safety gate that returns true when a user is editing, reviewing an action, or has unflushed writes. The loaded identifier must be embedded in the HTML or build asset; the endpoint must return the deployed identifier and discourage caching. The watcher remembers an attempted old/new revision in tab session storage to avoid stale-cache reload loops and does not reload when that storage is unavailable. An integrated client pauses new action dispatch while a newer version awaits safe reload. No remote code is evaluated or injected.

## Connect a site you control

The relay core uses only platform APIs. Any language can use its HTTP endpoint. Apply [schema.sql](schema.sql) once to a private SQLite or D1 database. In your own server, define validators that return a small sanitized payload or null. Use a distinct server-assigned room for each account, session and scope.

```js
import {createRelay} from './relay.mjs'
const relay = createRelay(env.DB, {
  events: { picked: x => Number.isSafeInteger(x?.index) ? {index:x.index} : null },
  actions: { annotate: x => typeof x?.text === 'string' && x.text.length <= 240
    ? {text:x.text} : null }
})
// Behind your site's owner authorization, after permission is granted
const grant = await relay.grant(room, ['observe','annotate'], 'guide', 900000)
// Route the agent endpoint GET and POST through relay.handle(request).
// From an authenticated application handler
await relay.publish(room,{id:interactionId,kind:'picked',data:{index:3}})
const actions = await relay.commands(room, lastAppliedSequence)
// Render an allowed annotation as text and acknowledge its ID in your app.
await relay.revoke(room,'guide') // on disconnect
```

Keep database, grant issuance and room selection on the server. Authenticate the human, check membership and same-origin writes, and show who is connected and how to stop. Deliver the returned grant once over a private channel to that agent. Never put it in the page, a URL, source, logs or screenshots. Only a digest is stored. Authorization is scoped to one room, one or more named permissions and up to 24 hours. A grant with only `observe` is read-only. Revocation stops future access and cannot retract messages already delivered. Close a room by rotating its ID, revoking grants and ignoring any queued work for it. Set retention and rate limits in your host. The library retains history until the host removes it.

## Connect an agent

```js
import {agent} from './client.mjs'
const a = agent(httpsEndpoint, grantToken)
await a.watch(async event => {
  await a.send('annotate',{text:'Try comparing these two.'},'guide-'+event.seq)
  await saveCursor(event.seq)
}, {after:await loadCursor(),signal:abortController.signal})
```

For legacy bearer grants, send `X-Relay-Grant: Bearer <token>` or `Authorization: Bearer <token>` over HTTPS. Pairing grants require the DPoP endpoint and fresh proof described above. GET with `?after=0&wait=15000` returns up to 64 ordered events, each containing seq, id, kind, data and sent (epoch milliseconds). An empty array means the bounded wait elapsed. Reconnect with the last processed sequence. The adapter uses long polling with a 20 second maximum, so it works behind ordinary HTTP gateways. Keep a listener running to receive events. This library never starts a model or wakes a closed chat.

POST JSON `{"id":"note-1","kind":"annotate","data":{"text":"Check the units."}}` to the same endpoint. Its response is a storage receipt. Have your app publish a distinct acknowledgment after it applies the change. Retry with the same ID and payload after uncertain delivery. Conflicting reuse returns 409. Invalid input returns 400, missing or expired permission 401, missing scope 403. Treat all inbound data as untrusted. Allow only named operations and validate their arguments again where they execute. Avoid passing secrets or unrestricted page content. Arbitrary script execution and third-party site access are outside the protocol.
