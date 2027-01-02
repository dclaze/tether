# Temporary pairing diagnostics

The Android build is silent by default. For a time-limited owner-requested debug
build, explicitly set `-PtemporaryPairingDiagnostics=true` when building. Install
the matching build only after the broker route and machine helper have been
updated. This captures a small fixed list of connection lifecycle codes for each
copied invitation; it does not collect clipboard contents, pages, URLs, arbitrary
error messages or device identifiers. This is not a crash-reporting SDK.

The host room capability authorizes writes and the joined peer capability
reads the codes in room state. No event is a pairing approval. At most 16 codes
are sent and the broker retains at most 16 in its existing room record; each
record becomes inaccessible on room deletion or at the original room
room expiry and is removed by the existing cleanup mechanism. The machine
retains only the last observed allowlisted codes in memory for up to ten minutes
after room expiry, until another connection starts, or until the process exits.
The helper's sanitized failure stage, reason and HTTP status are retained in
memory for up to ten minutes after failure, until a new explicit attempt starts,
successful connection, or process exit. Automatic retries preserve that failure
briefly but clear the previous attempt's phone event list.
This does not keep the room, invitation, or a device connection alive, and it
does not write diagnostics to disk. With the app killed before transmission, no
event is recovered; errors after room deletion cannot be diagnosed with this mechanism.
The same existing room and per-IP rate limits apply. Disable the build flag in
subsequent builds after debugging.

The MCP status field `pairingDiagnostics` is a list of allowlisted codes when
the compatible peer has received them; absence means no report was observed,
not that the phone is healthy. Do not log raw invitation data while triaging.

## Connection trace

`tether_trace` (console command `trace`) returns a bounded in-memory timeline
of at most 64 fixed lifecycle events with elapsed milliseconds measured by the
agent. It includes the broker's observed approval, agent negotiation and
channel state, and whether an action was sent, allowed, denied or timed out.
On a compatible diagnostics-enabled phone and broker it also includes fixed
phone-side approval and offer events. The times for phone events are when the
agent observed them, not when they occurred on the phone. Since phone events
are asynchronous and the room is deleted after connection, some may not arrive;
absence does not prove a phase did not happen. A broker approval with no offer
appears as `waiting-for-offer`, distinct from a request awaiting approval.

The trace never includes invitation fields, URLs, page content, action
arguments, device identifiers or arbitrary error strings. It is cleared when a
new attempt starts and at most ten minutes after closure; no trace is written
to disk by this feature. Existing per-action approval and no-retry rules remain
in force. Upgrading only one component cannot retroactively recover a previous
attempt, and an accepted display command still requires a separate rendering
check.
