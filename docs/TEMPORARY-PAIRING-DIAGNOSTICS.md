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
record becomes inaccessible on room deletion or at the original two-minute
room expiry and is removed by the existing cleanup mechanism. The machine
retains the last observed codes in its process status until room expiry, another
connection starts, or it exits. With the app killed before transmission, no event is
recovered; errors after room deletion cannot be diagnosed with this mechanism.
The same existing room and per-IP rate limits apply. Disable the build flag in
subsequent builds after debugging.

The MCP status field `pairingDiagnostics` is a list of allowlisted codes when
the compatible peer has received them; absence means no report was observed,
not that the phone is healthy. Do not log raw invitation data while triaging.
