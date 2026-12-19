# Site Signal Relay

[Download the desktop extension](https://github.com/dclaze/site-signal-relay/releases/latest/download/site-signal-relay.mcpb) · [Release notes](https://github.com/dclaze/site-signal-relay/releases) · [HTTP integration](#connect-a-site-you-control)

Hand an agent a single website for ten minutes. You choose the site in a fresh Chrome window, decide what the agent sees and keep a separate **Stop sharing** button. The website needs no changes.

| When you want to… | Use |
| --- | --- |
| Work on an existing website | The local MCP server and control desk |
| Share a website you build, with site-defined agent actions and safe reload | The opt-in website SDK |
| Connect another client or send precise application events | The HTTP relay in your site's backend |

## Use an existing website

Open the [MCPB bundle](https://github.com/dclaze/site-signal-relay/releases/latest/download/site-signal-relay.mcpb) in a compatible desktop agent with Node 22.13+ and installed Google Chrome. Ask the agent to open Site Signal Relay. In the control desk, open your site and choose **Watch only** or **Hand over control**. The browser starts with an empty profile. You can sign in yourself before sharing. Leave individual review on to approve each operation.

![The local approval panel asks whether to let an agent click Show recent deliveries. The example uses synthetic inventory data.](browser/approval.png)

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

## Development

Use Node 22.13+ and Chrome. `npm ci --ignore-scripts` installs locked dependencies. `npm test` runs the protocol suite and browser tests. `npm start` runs an in-memory HTTP exchange. `npm run bundle` builds a desktop extension in a temporary staging directory on a POSIX host. Tests use an isolated browser and synthetic fixtures.

## Opt-in website SDK

Use the browser-compatible `site.mjs` module and the `site-endpoint.mjs` server adapter in any site you control. Existing browser tabs must load the integrated page before this SDK can operate. The server's existing owner/session authentication supplies the authority to share; the SDK uses the human's same-origin session cookie without receiving the agent's grant token.

### Server integration

Apply the updated `schema.sql` (the new claim table is additive). Define narrow server-side validators for each event and action. When the authenticated owner explicitly authorizes an agent, issue a dedicated room and bind it to the owner's authorized session. Include an expiry and display the granted agent label and rights in the site UI.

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

Send `X-Relay-Grant: Bearer <token>` or `Authorization: Bearer <token>` over HTTPS. GET with `?after=0&wait=15000` returns up to 64 ordered events, each containing seq, id, kind, data and sent (epoch milliseconds). An empty array means the bounded wait elapsed. Reconnect with the last processed sequence. The adapter uses long polling with a 20 second maximum, so it works behind ordinary HTTP gateways. Keep a listener running to receive events. This library never starts a model or wakes a closed chat.

POST JSON `{"id":"note-1","kind":"annotate","data":{"text":"Check the units."}}` to the same endpoint. Its response is a storage receipt. Have your app publish a distinct acknowledgment after it applies the change. Retry with the same ID and payload after uncertain delivery. Conflicting reuse returns 409. Invalid input returns 400, missing or expired permission 401, missing scope 403. Treat all inbound data as untrusted. Allow only named operations and validate their arguments again where they execute. Avoid passing secrets or unrestricted page content. Arbitrary script execution and third-party site access are outside the protocol.
