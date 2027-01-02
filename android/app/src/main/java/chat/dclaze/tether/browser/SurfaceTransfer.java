package chat.dclaze.tether.browser;

import org.json.JSONObject;
import android.os.SystemClock;

/** One ordered, bounded UTF-16 transfer per foreground peer. */
final class SurfaceTransfer {
    final StringBuilder buffer = new StringBuilder();
    private final String id;
    private final long epoch, started = SystemClock.elapsedRealtime();
    SurfaceTransfer(String id, long epoch) { this.id = id; this.epoch = epoch; }
    boolean add(JSONObject packet, long current) {
        String part = packet.optString("part", "");
        if (current != epoch || SystemClock.elapsedRealtime() - started > 25000
            || !id.equals(packet.optString("id")) || packet.optInt("offset", -1) != buffer.length()
            || part.isEmpty() || part.length() > 12000 || buffer.length() + part.length() > 4194304
            || (!packet.optBoolean("last") && part.length() != 12000)) return false;
        buffer.append(part);
        return true;
    }
}
