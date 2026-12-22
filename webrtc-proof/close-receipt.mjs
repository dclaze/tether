const closeReasons = new Set(['denied', 'cancelled', 'expired', 'error', 'ended']);

// Read only fixed codes for this already-authenticated, short-lived room.
export function readCloseReceipt(state, deadline) {
  if (!Object.hasOwn(state, 'closeReason')) return null;
  if (!closeReasons.has(state.closeReason) || state.joined !== true || state.approved !== false ||
      state.expiresAt !== deadline || !Array.isArray(state.messages) || state.messages.length !== 0) {
    throw new Error('Invalid close receipt');
  }
  return state.closeReason;
}
