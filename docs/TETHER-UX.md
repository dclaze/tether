# Tether experience guidelines

Tether is a shared surface for an assistant and its owner. Jolt is the friendly face of that relationship: expressive, warm, and easy to understand. The interface around Jolt should be equally considered, especially when the owner is deciding who can see or control something.

## Make the next step obvious

- Keep the home screen focused: one primary action, recognizable share and settings icons with accessible labels, and a short first-use line explaining Tether. Put deeper controls in settings. Use “+ Add agent” for the disconnected action, reflecting the planned multi-agent experience; describe the current single-connection limit honestly and avoid unexplained technical jargon.
- Show the actual state in place: preparing an invitation, waiting for an assistant, review required, connecting, connected, reconnecting, closed, or revocation pending. A passive status must not look like an action; when action is needed, make the button say what it does. Only after an owner grant and successful transport connection, animate the primary action to a check and collapse it into a compact connected control with an equivalent text and screen-reader label; respect reduced-motion settings show the current access mode when space permits, keep connection details and Disconnect reachable, and do not show “+ Add agent” while the current single connection is active.
- Show a clear route to review a pending request, and a visible way to disconnect an active connection. Explain the granted access mode when the owner opens connection details.
- An invitation is private and expires. When copying is used, explain that the private invitation is placed on the clipboard and must be pasted into a trusted conversation, where its contents may be visible; show expiry and Cancel while waiting, and explain that the owner must return to approve. Do not imply that copying or joining grants access.

## Make consent easy to understand

- Offer an explicit, reachable choice for each access level, in plain language. Neither broad control nor persistent pairing is preselected. Make deny or cancel easy to find.
- Describe what each choice allows, when it ends, and what happens in the background. Ask-each-time access ends when the owner leaves. Session access also disconnects on leaving unless the owner enabled eligible background continuation; page control pauses while Tether is offscreen. Background Jolt and persistent pairing require separate owner approval and applicable Android permissions. Preserve the conditional disclosure that a connection service can see the public IP address.
- Do not promise that all sensitive actions will be detected: current safeguards catch some cases and may still ask for approval. Never label a dispatched request as viewed, installed, approved, or completed without the relevant confirmation.
- Keep connection, sharing, viewer admission, viewer control, agent updates, and persistent pairing as distinct permissions. Revocation must remain available and must be presented as pending if it has not been confirmed.

## Make connection visible

- Represent Jolt and the other harness as peers. A harness may supply its own image and name; treat both as self-reported, not proof of identity, and provide a safe fallback.
- Animate movement between Jolt and the harness while establishing a connection. Once the selected transport is known, depict direct peer-to-peer as Jolt ↔ harness, and relay as Jolt ↔ Internet ↔ harness. Show “connecting” or “path unknown” until the actual transport is known; never invent a direct or relay path.
- Motion should explain state, stop when it no longer helps, and respect reduced-motion settings. Meaning must remain available as text and to screen readers.
- When the assistant presents content or needs a decision, let Jolt react and show a short bubble. Do not announce routine polling or expose sensitive page content. Keep decision controls usable and avoid duplicate floating bubbles over them.

## Match Jolt's care

Use the established lavender canvas (`#EFE0F7`), plum primary (`#5B386F`), dark text (`#422753`), light surface (`#F9F1FC`) and soft secondary (`#DEC5EB`) as a starting palette. Favor rounded surfaces, sentence-case labels, readable type, generous spacing, and restrained motion. Jolt remains the visual focus; controls should feel like the same product, not a separate system utility.

Use platform controls where they help and style or arrange them consistently with the app. Consent choices should be equally legible, with the owner’s scope and a visible way to decline; avoid long all-caps option lists or clipboard overlays covering an action. Preserve system permission prompts and their meaning. Verify contrast against the actual background, support large text and screen readers, use at least 48dp touch targets, and keep important actions reachable with the keyboard, system bars, and clipboard overlays present.

## Review before shipping

Capture real rendered screens at 320dp, with 200% text and in landscape for home, invitation, waiting, approval, connecting, connected, reconnecting, denied, expired and revoked states. Exercise direct and relay/unknown path displays only with matching transport evidence. Test both approval modes, persistent-pairing and background-permission setup, clipboard overlays, a real tap through each choice, screen-reader focus and announcement of state changes, reduced motion, status-bar contrast, and decision controls with Jolt visible. Record emulator versus physical-device evidence separately; a screenshot or dispatched action alone does not prove an owner saw or approved it.
