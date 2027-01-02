# Optional Tether machine service

Use the direct MCP server (`npm run mcp:agent`) or local console (`node webrtc-proof/mcp-console.mjs`) as before for a short-lived connection. The optional machine service owns one long-lived console and WebRTC peer, so separate agent processes can use the same approved connection. It does not approve phone actions or re-run uncertain actions.

Requirements are macOS, Node 22.13 or newer, the repository's npm dependencies, and Chrome or a Playwright Chromium installation. The service has no public listener. Its control socket is reachable by trusted processes running as the same macOS user. Service discovery is by name under a private mode-0700 runtime directory; the socket is mode 0600. Concurrent starts for the same name use the same service. Registry files contain only process IDs.

## Use the service

```sh
npm ci --ignore-scripts
node webrtc-proof/durable-agent.mjs start
printf '%s\n' '{"type":"status"}' | node webrtc-proof/durable-agent.mjs call default
```

The service is named `default` unless an explicit name follows `start`. Commands use the same schema as the original local console. For instance, `connect_link` creates an ordinary one-use invitation that still requires explicit phone approval. All browser, canvas, Jolt, decision, event and disconnect commands are available. `call` accepts a name or the returned socket path. An individual caller can exit without ending the service or its connection. Other callers receive a busy result while an action is in progress. Check status before deciding whether another action is appropriate.

The JavaScript client exposes the same interface:

```js
import { startTether, callTether } from 'site-signal-relay/tether-agent';

await startTether('default');
const status = await callTether('default', { type: 'status' });
const result = await callTether('default', {
  type: 'jolt_message',
  arguments: { text: 'Ready when you are.' }
});
```

An invitation link is a private capability. Deliver it only to the phone owner. Screenshot responses contain a private local image path, which is cleaned by the console when it stops. Owner permissions and the original per-action restrictions apply to every client.

## Persistent pairing

The signaling service must support persistent pairing and admit the machine's public enrollment key. A persistent approval on the phone is distinct from an ordinary per-session grant. The machine keeps a pairing credential in a caller-selected owner-private file. Use a persistent private directory (mode 0700) outside the runtime socket directory, with an absolute path to a new credential file.

Create the machine enrollment once, using the owner-provisioned enrollment ID:

```sh
node webrtc-proof/enrollment-key.mjs generate 0-mini /absolute/private/machine.key
```

This creates a mode-0600 Ed25519 seed file and emits only the public enrollment manifest. An authorized service administrator provisions the public manifest using the protocol's enrollment administration tool. See [Persistent pairing protocol](../sharing/persistent-pairing.md). Keep the private seed on the machine; never publish it or the pairing file. The enrollment environment contains the ID and the **path** to the private seed:

```sh
export TETHER_PAIR_ENROLLMENT_ID=0-mini
export TETHER_PAIR_ENROLLMENT_KEY_FILE=/absolute/private/machine.key
node webrtc-proof/durable-agent.mjs start default
printf '%s\n' '{"type":"connect_persistent","arguments":{"pairFile":"/absolute/private/phone.json"}}' |
  node webrtc-proof/durable-agent.mjs call default
```

The first caller receives a private App Link; the phone owner explicitly chooses persistent approval. After an approved room loses its direct connection, the machine checks the persistent grant and negotiates a fresh encrypted WebRTC room with the phone. A failed helper or Chromium process is recreated while the grant remains available. Repeated offline attempts back off to five minutes with slower room polling, resetting after a connection or a changed grant state. Updated agent rooms expire after approximately ten minutes; older room creators retain the two-minute default. Authorization is checked periodically (about every 15 seconds while connected). If a previously approved grant cannot be checked for 45 seconds, machine actions fail closed while reconnection is attempted.

An ordinary connection remains available without machine enrollment. The persistent pairing does not grant new actions or survive owner revocation. A phone application must also be running with its applicable Android background permissions for a reconnect to succeed.

- `stop` shuts the machine service down and suspends its current connection. It preserves an approved persistent credential.
- `resume_persistent` with the same `pairFile` starts a fresh negotiation after restarting a stopped service. The server must still report the pair approved.
- `disconnect` explicitly ends an active connection and revokes its persistent grant when present. Revocation intent is persisted locally before contacting the server. If confirmation is unavailable, the service reports `revocation-pending`, retries with bounded backoff, and refuses to resume that credential.
- `revoke_persistent` with the same `pairFile` revokes a grant while its peer is not running. The owner may also revoke on the phone. The authorization becomes revocation-only before a machine DELETE, and confirmed revocation removes the stored machine credential. A restarted login service retries any pending revoke instead of resuming the pair.

## Optional macOS login service

For automatic resume after machine login or an unexpected process exit, install the optional user LaunchAgent from a stable repository checkout. Stop an existing detached service of the same name before switching to launchd. Supply the exact persistent pairing credential path; installation may also precede creation of that file.

```sh
node webrtc-proof/launchd-service.mjs install default /absolute/private/phone.json
```

The installer writes an owner-private LaunchAgent using the current Node executable and repository paths. Its login environment records allowlisted paths and public enrollment ID, optional `CHROMIUM_PATH`, and optional display-only `TETHER_HARNESS_NAME` and absolute `TETHER_HARNESS_AVATAR_FILE`. The installer records the avatar file path, never its bytes. Configure these variables before installing a new job. The configured PNG must be local, up to 128 × 128 and 6 KiB. A missing or invalid configuration uses the generic identity. It suppresses stdout and stderr. The machine service starts at login, restarts after unsuccessful exits, and resumes an existing authorized pairing without a new owner approval. If installation occurs outside an active GUI login, the result reports `loaded:false` and the LaunchAgent is available at the next login. Deliberate `stop` exits successfully and suspends the service. An authorized machine operator can resume the installed job through launchd with `launchctl kickstart gui/$(id -u)/org.tether.agent.default`.

A caller of the named service or MCP tools may supply connection-specific `harness: { name, avatarPng }` in `connect`, `connect_link`, `connect_persistent`, or `resume_persistent` arguments (MCP names have the `tether_` prefix). Either field is optional, but at least one is required when `harness` is supplied. `avatarPng` is ordinary base64 PNG data, up to 8192 characters representing at most 6 KiB and 128 × 128 pixels. The override replaces the login default for that helper and persists only in memory through its reconnect attempts. No local file path or URL is accepted through that caller field. The SDK supplies the explicit metadata, and the phone labels the harness identity unverified. Neither a login credential nor the LaunchAgent plist stores the supplied image. After a machine-service restart, any auto-resume uses the configured login default.

The current pairing mechanism has no automatic key rotation. If the owner revokes the pair, the login service can remain running in a closed state and does not recreate the pair. New pairing requires a new explicit phone approval.

## Verification

`npm test` exercises named service reuse, private socket and key files, launch configuration and original MCP behavior. The local TLS WebRTC fixture can also run the existing loopback test with `TETHER_TEST_DURABLE=1`; it terminates an individual caller during an action, then reconnects another caller to the same WebRTC peer without repeating that action. See the Android integration fixture for persistent machine/phone re-pairing and explicit revocation tests. A local LaunchAgent configuration test is not evidence of a physical-device login/reboot test.

The `durable-agent.mjs call` client attaches its validated `CODEX_THREAD_ID` to connection requests when present, unless the caller explicitly supplies a session ID or conversation URL. The shared daemon does not infer a caller identity from its own process environment. This metadata is unverified and unavailable when a client does not supply it.
