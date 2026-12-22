# Pairing close receipts

Only a build explicitly configured with `-PtemporaryPairingDiagnostics=true`
sends a receipt; ordinary builds keep immediate DELETE. When the diagnostic
phone is still waiting for approval, it can close the room with a
host-capability-authenticated request and one fixed category: `denied`,
`cancelled`, `expired`, `error`, or `ended`. `expired` means the phone's clock
judged the invitation expired; the machine's own `invitation-expired` is a
separate observation. No timestamp, clipboard, screen contents, exception or
arbitrary text is transmitted as a reason.

The close is one atomic transition: the broker removes the host and invitation
capabilities, encrypted profile and signal payloads, and retains only the peer
capability digest, fixed category, rate counters and original deadline. The
existing bounded room slot and route expire two minutes after close, including
when the original room deadline has passed. Only the authenticated joined peer
can read the receipt; no approval, signal or control action remains. Ordinary
DELETE still removes the room and route immediately. If the broker lacks the
endpoint or cannot record a receipt, the phone falls back to DELETE, so a
receipt can be absent; absence does not identify a cause.

The machine polls briefly after the original deadline to catch a close racing
expiry, then stores only allowlisted reason and stage in short-lived local
status. A phone that dies before sending cannot report a reason. This feature
does not infer owner denial from expiration or an unavailable broker.
