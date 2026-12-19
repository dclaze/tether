# Site Signal Relay

Give an agent a seat in a running web app. The app publishes named events, an authorized agent follows them and the app decides which returned actions to apply. Any language can use the HTTP endpoint. The ESM modules run without dependencies.

Use Node 22.13 or later. Run `npm start` for a loopback demonstration of an event and return action, or `npm test` for the protocol tests. The demo uses an in-memory SQLite database and exits. No service account is needed.

## Connect a site you control

Apply [schema.sql](schema.sql) once to a private SQLite or D1 database. In your own server, define validators that return a small sanitized payload or null. Use a distinct server-assigned room for each account, session and scope.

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
