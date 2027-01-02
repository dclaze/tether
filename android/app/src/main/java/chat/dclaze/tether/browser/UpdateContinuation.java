package chat.dclaze.tether.browser;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One signed replacement, one authenticated peer. Never populated from a link or clipboard. */
final class UpdateContinuation {
    private final Context app;
    private final String requestId;
    private final Consumer<JSONObject> send;
    private final CountDownLatch ready = new CountDownLatch(1);
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean cancelled;
    private volatile String room;
    private JSONObject host;

    UpdateContinuation(Context context, String id, Consumer<JSONObject> sender) {
        app = context.getApplicationContext();
        requestId = id;
        send = sender;
    }

    void prepare(long target) throws Exception {
        if (cancelled) throw new IllegalStateException();
        String origin = BuildConfig.AGENT_SIGNALING_ORIGIN.replaceFirst("/$", "");
        JSONObject created = AgentRendezvous.createUpdateRoom(origin);
        room = created.getString("id");
        long expiry = created.getLong("expiresAt");
        String key = AgentSignalCrypto.newKey();
        String hostToken = created.getString("hostToken");
        String inviteToken = created.getString("inviteToken");
        if (!room.matches("[A-Za-z0-9_-]{22}") || !hostToken.matches("[A-Za-z0-9_-]{43}")
            || !inviteToken.matches("[A-Za-z0-9_-]{43}") || !live(expiry)) throw new IllegalStateException();
        host = new JSONObject().put("origin", origin).put("id", room).put("hostToken", hostToken)
            .put("expiresAt", expiry).put("key", key).put("target", target);
        JSONObject invite = new JSONObject().put("origin", origin).put("id", room).put("inviteToken", inviteToken)
            .put("expiresAt", expiry).put("key", key);
        JSONObject packet = new JSONObject().put("type", "update-resume").put("id", requestId).put("invitation", invite);
        main.post(() -> { if (!cancelled) send.accept(packet); });
        if (!ready.await(12, TimeUnit.SECONDS) || cancelled) throw new IllegalStateException("Update handoff unavailable");
    }

    void acknowledge(String id, String claimedRoom) {
        if (requestId.equals(id) && claimedRoom.equals(room)) ready.countDown();
    }

    boolean arm() {
        return !cancelled && host != null && live(host.optLong("expiresAt"))
            && new PendingAgentInvitationStore(app, true).write(host);
    }

    void cancel() {
        cancelled = true;
        ready.countDown();
        if (room == null) return;
        clear(app);
        main.post(() -> {
            try { send.accept(new JSONObject().put("type", "update-cancel").put("room", room)); }
            catch (Exception ignored) { }
        });
    }

    static boolean live(long expiry) {
        long now = System.currentTimeMillis();
        return expiry > now && expiry <= now + 605000;
    }

    static void clear(Context context) {
        if (context.getSharedPreferences("agentUpdateRoom", Context.MODE_PRIVATE).contains("pending"))
            new PendingAgentInvitationStore(context, true).clear();
    }

    static boolean pending(Context context) {
        return context.getSharedPreferences("agentUpdateRoom", Context.MODE_PRIVATE).contains("pending");
    }

    static synchronized JSONObject take(Context context) {
        if (!pending(context)) return null;
        PendingAgentInvitationStore vault = new PendingAgentInvitationStore(context, true);
        JSONObject saved = vault.read();
        if (saved == null) return null;
        long target = saved.optLong("target", -1);
        if (target > BuildConfig.VERSION_CODE && live(saved.optLong("expiresAt"))) return null;
        vault.clear();
        if (pending(context) || target != BuildConfig.VERSION_CODE || !live(saved.optLong("expiresAt"))
            || !AgentSelfUpdate.enabled(context) || !context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE)
                .getBoolean("keepSessionOnSwitch", true)
            || !saved.optString("origin").equals(BuildConfig.AGENT_SIGNALING_ORIGIN.replaceFirst("/$", ""))
            || !saved.optString("id").matches("[A-Za-z0-9_-]{22}")
            || !saved.optString("hostToken").matches("[A-Za-z0-9_-]{43}")
            || !saved.optString("key").matches("[A-Za-z0-9_-]{43}")) return null;
        JSONObject status = AgentSelfUpdate.status(context);
        return "installed".equals(status.optString("state")) && status.optLong("targetVersionCode") == target
            && status.optLong("installedVersionCode") == target ? saved : null;
    }
}
