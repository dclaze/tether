# Tether shared browser relay

Run a local relay with Node 22:

```
node sharing/server.mjs
node --test sharing/*.test.mjs
```

The relay listens on loopback port 8787 by default. A remote deployment must use HTTPS, set `SHARING_PUBLIC_ORIGIN` to its trusted public origin, and apply authenticated audience/admission controls at the hosting layer. For Cloudflare Workers, bundle `sharing/worker.mjs` as ESM using the included esbuild script, bind D1 as `DB`, and apply `sharing/schema.sql`. Configure a scheduled cleanup invocation where supported. The adapter removes expired rows on new requests, with scheduled cleanup also available; expiry is enforced before every authorized state response. Local memory storage erases expired rows on its timer.

All API requests use JSON unless otherwise noted. Tokens are sent only in `Authorization: Bearer …`; invitation tokens in viewer URLs are fragments, and the viewer exchanges them for its own unique participant token then removes the fragment from its address bar.

| Request | Caller | Payload/result |
| --- | --- | --- |
| POST /v1/sessions | host admission | `{name}` → 201 `{id,hostToken,viewerToken,viewerUrl,expiresAt}` |
| POST /v1/sessions/{id}/join | invitation | `{name}` → 201 `{participantId,participantToken}` |
| POST /v1/sessions/{id}/frame | host | `{image,width,height}` → `{sequence}`; data URI JPEG/PNG, max 1,500,000 characters |
| GET /v1/sessions/{id}/state?after=0 | host or participant | `{hostName,frame,participants,events,cursor,expiresAt}` |
| POST /v1/sessions/{id}/pointer | participant | `{action,x,y,frameSequence,...}` → `{cursor}` |
| POST /v1/sessions/{id}/request-control | participant | `{}` → `{requested}` |
| POST /v1/sessions/{id}/control | host | `{participantId,allowed}` → `{allowed}` |
| DELETE /v1/sessions/{id} | host | `{ended:true}` |

State frame is `null` before first upload, otherwise includes image, width, height, sequence. Each participant has id, name, color, allowed, requested, online and pointer (normalized x/y or null). `expiresAt` is epoch milliseconds. `cursor` is the event sequence, independent of frame sequence.

Pointer moves and taps carry normalized coordinates [0,1]. View-only taps are visible pings. A tap can execute only after an explicit grant and submission against a recent frame. Granted viewers can additionally send `scroll` with numerical deltaX/deltaY (CSS pixels within ±1000), `type` with text up to 200 characters, and `key` with key Backspace or Enter. Those control actions and their text are delivered exclusively to the host while the grant remains active. Every native host must independently ensure the event belongs to the currently visible page/frame, and check sensitive input restrictions before executing any action. Host cursor processing must only execute each event once.

Sessions expire after 30 minutes or 20 seconds without frames, whichever comes first. Hosts should upload at least once every 10 seconds and explicitly stop on backgrounding/close. There are at most 12 sessions and eight viewers per session by default. Frame uploads are limited to 10 per second, pointer moves to about 12 per second and taps/text/key to four per second. Only the latest frame and a bounded recent queue of 128 events are retained. Viewers poll every 450 ms. The API is a screenshot-and-control preview using HTTP, not a video streaming protocol.
