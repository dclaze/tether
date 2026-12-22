package chat.dclaze.tether.browser;

/** Fixed diagnostic category, or null for ordinary immediate room deletion. */
final class PairingClosePolicy {
    static String reason(boolean diagnostics, boolean viewer, boolean approved, String state, String pending) {
        if (!diagnostics || viewer || approved) return null;
        if ("invite-expired".equals(state)) return "expired";
        if ("denied".equals(pending) || "cancelled".equals(pending) || "error".equals(pending)) return pending;
        return "ended";
    }
}
