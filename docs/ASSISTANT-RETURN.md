# Returning to an assistant conversation

An agent may explicitly provide `harness.sessionUrl` when creating or resuming a
Tether connection. The value is self-reported and is never used for identity or
authorization. Tether shows an **Open assistant conversation** action only while
connected, and opens it only after the owner taps it. If no compatible app is
available, it shows a message instead of changing the current page.

Only exact `codex://threads/<UUID>` and `https://chatgpt.com/c/<UUID>` values
are accepted; query strings, fragments, credentials, paths and other domains
are rejected. Do not put invitations or other capabilities in this field. The
profile is sent through the existing sealed connection metadata, and the URL is
not returned by status or put into helper process arguments. Omitting the field
keeps the action hidden. A harness override replaces machine-default metadata;
it does not inherit a previous conversation URL.

Example MCP input with a synthetic thread ID:

```json
{"harness":{"name":"Codex","sessionUrl":"codex://threads/01a294d0-dca4-71a1-8a8a-5c70447cd158"}}
```

The `codex://` form has desktop support; this change does not establish that it
opens a Codex conversation on Android. Supply a destination only when its
actual conversation and platform support are known. A machine-owned service can
serve multiple sessions; it must receive each session's link explicitly rather
than inferring one from machine identity. The link is not persisted across a
machine-service restart unless the caller supplies it again.
