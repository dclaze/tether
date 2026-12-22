package chat.dclaze.tether.browser;

/** A bounded allowance for device wall-clock skew; the broker is authoritative. */
final class BrokerDeadline {
    static final long SKEW_GRACE_MS = 30_000;

    private BrokerDeadline() { }

    static boolean live(long deadline) { return liveAt(deadline, System.currentTimeMillis()); }
    static boolean liveAt(long deadline, long now) { return deadline > 0 && deadline > now - SKEW_GRACE_MS; }
    static boolean plausible(long deadline, long now, long maximumFutureMs) {
        return liveAt(deadline, now) && deadline <= now + maximumFutureMs + SKEW_GRACE_MS;
    }
    static long localDeadline(long deadline) { return deadline + SKEW_GRACE_MS; }
    static long remaining(long deadline) { return Math.max(0, localDeadline(deadline) - System.currentTimeMillis()); }
}
