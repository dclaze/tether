package chat.dclaze.tether.browser;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class AgentRendezvous implements AgentPeer.Listener {
    public interface Listener {
        void onState(String state);
        void onInviteReady();
        boolean onOpenUi(String source);
        default boolean onDecision(String source, JSONArray options) { return false; }
        default android.view.View canvas() { return null; }
        default boolean browserVisible() { return true; }
        default boolean onCanvasAction(String type, String message) { return false; }
        default JSONObject onCanvasState() { return new JSONObject(); }
        default void onBackgroundMessage(String message) { }
        default void onViewerMessage(String packet) { }
    }

    public interface BackgroundLifecycle {
        default boolean prepare(Activity activity, AgentRendezvous session) { return false; }
        default void attention(AgentRendezvous session, String type, String message, java.util.function.Consumer<Boolean> reply) { reply.accept(false); }
        default boolean held(AgentRendezvous session) { return false; }
        default void release(AgentRendezvous session) { }
    }

    private static AgentRendezvous shared;
    private final Context context;
    private final BackgroundLifecycle background;
    private final boolean viewerMode;
    private Listener listener;
    private Activity attachedActivity;
    private String currentState = "stopped";
    private String pendingAttentionMessage;
    private final AgentPeer peer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private volatile long generation;
    private String base, room, hostToken, inviteToken, key;
    private String stunServer;
    private long expires;
    private boolean waitingForPeer, pendingPeer, approved;
    private volatile boolean networkApproved;
    private long viewerBackoff = 3500;
    private long nextViewerRequestAt;
    private boolean closed;
    private boolean foreground;
    private long cursor;

    private AgentRendezvous(Context context, BackgroundLifecycle background) { this(context, background, false); }

    private AgentRendezvous(Context context, BackgroundLifecycle background, boolean viewerMode) {
        this.context = context.getApplicationContext();
        this.background = background;
        this.viewerMode = viewerMode;
        peer = new AgentPeer(context, this, viewerMode);
    }

    public AgentRendezvous(Activity activity, WebView browser, Listener listener) {
        this(activity, new BackgroundLifecycle() {});
        attachedActivity = activity;
        this.listener = listener;
        peer.attach(activity, browser);
    }

    static AgentRendezvous viewer(Activity activity, WebView browser, Listener listener) {
        requireMain();
        AgentRendezvous connection = new AgentRendezvous(activity, new BackgroundLifecycle() {}, true);
        connection.attachedActivity = activity;
        connection.listener = listener;
        connection.peer.attach(activity, browser);
        return connection;
    }

    void setViewerRetention(boolean retained) { requireMain(); if (viewerMode) peer.setViewerRetention(retained); }

    void attachViewerUi(Activity activity, WebView browser) {
        requireMain();
        if (!viewerMode || closed) return;
        attachedActivity = activity;
        peer.attach(activity, browser);
        onForeground();
    }

    void detachViewerUi(Activity activity) {
        requireMain();
        if (!viewerMode || attachedActivity != activity) return;
        onBackground();
        peer.detachUi();
        attachedActivity = null;
        // The roster listener is lifecycle-independent and holds no detached Activity.
    }

    public static AgentRendezvous attach(Activity activity, WebView browser, Listener listener, BackgroundLifecycle background) {
        requireMain();
        if (shared == null || shared.closed) shared = new AgentRendezvous(activity, background);
        shared.attachedActivity = activity;
        shared.listener = listener;
        shared.peer.attach(activity, browser);
        listener.onState(shared.currentState);
        return shared;
    }

    public boolean backgroundAllowed() { return peer.retainsBackground(); }

    public void detach(Activity activity) {
        requireMain();
        if (attachedActivity != activity) return;
        onBackground();
        peer.detachUi();
        attachedActivity = null;
        listener = null;
    }

    public void destroyActivity(Activity activity) {
        requireMain();
        if (attachedActivity == activity) detach(activity);
        if (!peer.retainsBackground() && attachedActivity == null) close();
    }

    private void publishState(String state) {
        currentState = state;
        if (listener != null) listener.onState(state);
    }

    @Override public boolean prepareBackgroundRestore() {
        return attachedActivity != null && foreground && background.prepare(attachedActivity, this);
    }

    @Override public void backgroundAttention(String type, String message, java.util.function.Consumer<Boolean> reply) {
        long current = generation;
        background.attention(this, type, message, allowed -> {
            if (allowed && current == generation && "jolt_message".equals(type)) {
                if (foreground && listener != null) listener.onBackgroundMessage(message);
                else pendingAttentionMessage = message;
            }
            reply.accept(allowed && current == generation);
        });
    }

    public void revokeBackgroundRestore() {
        if (background.held(this)) stop();
    }

    public boolean start(String httpsOrigin) {
        return start(httpsOrigin, null);
    }

    public boolean start(String httpsOrigin, String stunUrl) {
        requireMain();
        if (base != null || closed) return false;
        if (!AgentPeer.validStun(stunUrl)) return false;
        try {
            URI uri = new URI(httpsOrigin);
            String path = uri.getRawPath();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null || path == null || path.length() > 128 || !path.matches("(?:/[A-Za-z0-9._~-]+)*/?") || path.matches(".*/\\.{1,2}(/.*)?")) return false;
            if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            base = new URI("https", null, uri.getHost(), uri.getPort(), path, null, null).toString();
        } catch (Exception invalid) { return false; }
        stunServer = stunUrl;
        long current = ++generation;
        String origin = base;
        publishState("creating-room");
        network.execute(() -> {
            try {
                JSONObject created = pacedRequest(origin, "POST", "/v1/rooms", null, new JSONObject());
                String id = created.getString("id"), token = created.getString("hostToken"), invitation = created.getString("inviteToken");
                long deadline = created.getLong("expiresAt");
                if (!id.matches("[A-Za-z0-9_-]{22}") || !token.matches("[A-Za-z0-9_-]{43}") || !invitation.matches("[A-Za-z0-9_-]{43}") || deadline <= System.currentTimeMillis() || deadline > System.currentTimeMillis() + 125000) throw new IllegalArgumentException("Invalid room");
                String signalKey = AgentSignalCrypto.newKey();
                main.post(() -> {
                    if (current != generation) { deleteRoom(origin, id, token); return; }
                    room = id; hostToken = token; inviteToken = invitation; key = signalKey; expires = deadline;
                    waitingForPeer = true;
                    publishState("invite-ready");
                    if (listener != null) listener.onInviteReady();
                    poll(current);
                });
            } catch (Exception failure) { fail(current); }
        });
        return true;
    }

    /** Adopt the host side of an assistant-created, already claimed room. No signaling
     * approval or data channel is created until the normal owner approval dialog. */
    boolean adoptAgentLink(String link) {
        requireMain();
        if (viewerMode || closed || !foreground || base != null || !"stopped".equals(currentState)) return false;
        final String origin, id, token, signalKey;
        final long deadline;
        try {
            origin = BuildConfig.AGENT_SIGNALING_ORIGIN.replaceFirst("/$", "");
            URI uri = new URI(link);
            if (origin.isEmpty() || link.length() > 4096 || uri.getRawFragment() == null
                || !link.substring(0, link.indexOf('#')).equals(origin + "/connect")
                || !uri.getRawFragment().matches("invite=[A-Za-z0-9_-]{1,3000}")) return false;
            String payload = new String(android.util.Base64.decode(uri.getRawFragment().substring(7),
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING), StandardCharsets.UTF_8);
            JSONObject invite = new JSONObject(payload);
            if (invite.length() != 6 || !"agent-host".equals(invite.getString("role")) || !origin.equals(invite.getString("origin"))) return false;
            id = invite.getString("id"); token = invite.getString("hostToken"); signalKey = invite.getString("key");
            deadline = invite.getLong("expiresAt");
            if (!id.matches("[A-Za-z0-9_-]{22}") || !token.matches("[A-Za-z0-9_-]{43}") || !signalKey.matches("[A-Za-z0-9_-]{43}")
                || deadline <= System.currentTimeMillis() || deadline > System.currentTimeMillis() + 125000) return false;
        } catch (Exception invalid) { return false; }
        String stun = BuildConfig.AGENT_STUN_SERVER.isEmpty() ? null : BuildConfig.AGENT_STUN_SERVER;
        if (!AgentPeer.validStun(stun)) return false;
        base = origin;
        stunServer = stun;
        long current = ++generation;
        publishState("creating-room");
        network.execute(() -> {
            try {
                JSONObject state = pacedRequest(origin, "GET", "/v1/rooms/" + id + "/state?after=0", token, null);
                if (state.getLong("expiresAt") != deadline || !state.getBoolean("joined") || state.getBoolean("approved")
                    || state.getJSONArray("messages").length() != 0 || System.currentTimeMillis() >= deadline) throw new IllegalArgumentException("Invalid room");
                main.post(() -> {
                    if (current != generation) return;
                    room = id; hostToken = token; key = signalKey; expires = deadline;
                    pendingPeer = true;
                    if (!peer.requestHostConnection(id, deadline, stunServer)) { stop(); return; }
                    main.postDelayed(() -> poll(current), 2000);
                });
            } catch (Exception failure) { fail(current); }
        });
        return true;
    }

    public boolean copyInvite() {
        requireMain();
        if (!foreground || Build.VERSION.SDK_INT < 33 || room == null || !waitingForPeer || System.currentTimeMillis() >= expires) return false;
        try {
            String invitation = viewerMode ? viewerLink() : privateInvitation();
            if (invitation == null) return false;
            ClipData clip = ClipData.newPlainText(viewerMode ? "Tether viewer invitation" : "Tether invitation", invitation);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
            ClipboardManager clipboard = (ClipboardManager) attachedActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(clip);
            return true;
        } catch (Exception unavailable) { return false; }
    }

    String viewerLink() {
        requireMain();
        if (!viewerMode) return null;
        String invitation = privateInvitation();
        if (invitation == null) return null;
        String fragment = android.util.Base64.encodeToString(invitation.getBytes(StandardCharsets.UTF_8), android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
        return base + "/viewer#invite=" + fragment;
    }

    String privateInvitation() {
        requireMain();
        if (!foreground || room == null || !waitingForPeer || System.currentTimeMillis() >= expires) return null;
        try {
            JSONObject invitation = new JSONObject().put("origin", base).put("id", room).put("inviteToken", inviteToken).put("key", key).put("expiresAt", expires);
            if (viewerMode) invitation.put("role", "viewer");
            return invitation.toString();
        } catch (Exception unavailable) { return null; }
    }

    boolean sendViewerPacket(String packet) { requireMain(); return viewerMode && peer.sendViewerPacket(packet); }
    @Override public void onViewerMessage(String packet) { if (viewerMode && listener != null) listener.onViewerMessage(packet); }

    public void onForeground() {
        requireMain();
        foreground = true;
        peer.onForeground();
        if (listener != null && pendingAttentionMessage != null) {
            listener.onBackgroundMessage(pendingAttentionMessage);
            pendingAttentionMessage = null;
        }
    }

    public void onBackground() {
        requireMain();
        foreground = false;
        peer.onBackground();
        if (approved && !peer.retainsBackground()) stop();
    }

    public void stop() {
        requireMain();
        long previous = ++generation;
        String origin = base, id = room, token = hostToken;
        base = room = hostToken = inviteToken = key = null;
        stunServer = null;
        expires = cursor = 0;
        waitingForPeer = pendingPeer = approved = networkApproved = false;
        pendingAttentionMessage = null;
        peer.stop();
        background.release(this);
        if (origin != null && id != null && token != null) deleteRoom(origin, id, token);
        if (previous == generation) publishState("stopped");
    }

    public void close() { requireMain(); if (!closed) { stop(); peer.close(); closed = true; if (shared == this) shared = null; } }

    boolean sendViewerChoice(String participantId, String name, String option) { requireMain(); return peer.sendViewerChoice(participantId, name, option); }

    public boolean sendSuggestion(String suggestion) { requireMain(); return peer.sendSuggestion(suggestion); }

    @Override public void onHostApproved() {
        requireMain();
        if (room == null || !pendingPeer || System.currentTimeMillis() >= expires) { stop(); return; }
        approved = true;
        long current = generation;
        String origin = base, id = room, token = hostToken;
        network.execute(() -> {
            try {
                JSONObject result = pacedRequest(origin, "POST", "/v1/rooms/" + id + "/approve", token, new JSONObject());
                if (!result.optBoolean("approved") || current != generation) throw new IllegalStateException("Approval failed");
                networkApproved = true;
            } catch (Exception failure) { fail(current); }
        });
    }

    @Override public void onOffer(String privateOfferJson) {
        requireMain();
        long current = generation;
        String origin = base, id = room, token = hostToken, signalKey = key;
        long deadline = expires;
        network.execute(() -> {
            try {
                if (current != generation || !networkApproved) throw new IllegalStateException("Not approved");
                JSONObject offer = validateEnvelope(privateOfferJson, id, deadline, "offer");
                AgentSignalCrypto.Sealed sealed = AgentSignalCrypto.seal(signalKey, id, deadline, "offer", offer.toString());
                JSONObject body = new JSONObject().put("type", "offer").put("iv", sealed.iv).put("ciphertext", sealed.ciphertext);
                pacedRequest(origin, "POST", "/v1/rooms/" + id + "/messages", token, body);
            } catch (Exception failure) { fail(current); }
        });
    }

    @Override public void onAnswer(String ignored) { }
    @Override public boolean onOpenUi(String source) { return listener != null && listener.onOpenUi(source); }
    @Override public boolean onDecision(String source, JSONArray options) { return listener != null && listener.onDecision(source, options); }
    @Override public android.view.View canvas() { return listener == null ? null : listener.canvas(); }
    @Override public boolean browserVisible() { return listener != null && listener.browserVisible(); }
    @Override public boolean onCanvasAction(String type, String message) { return listener != null && listener.onCanvasAction(type, message); }
    @Override public JSONObject onCanvasState() { return listener == null ? new JSONObject() : listener.onCanvasState(); }
    @Override public void onState(String state) {
        if ("stopped".equals(state)) {
            if (pendingPeer || approved) stop();
        } else if (state.startsWith("connected:")) {
            generation++;
            String origin = base, id = room, token = hostToken;
            base = room = hostToken = inviteToken = key = null;
            waitingForPeer = false;
            networkApproved = false;
            if (origin != null && id != null && token != null) deleteRoom(origin, id, token);
            publishState(state);
        } else publishState(state);
    }

    private void poll(long current) {
        if (current != generation || room == null) return;
        if (System.currentTimeMillis() >= expires) { stop(); return; }
        String origin = base, id = room, token = hostToken, signalKey = key;
        long deadline = expires, after = cursor;
        network.execute(() -> {
            try {
                JSONObject state = pacedRequest(origin, "GET", "/v1/rooms/" + id + "/state?after=" + after, token, null);
                if (state.getLong("expiresAt") != deadline) throw new IllegalStateException("Expiry mismatch");
                boolean joined = state.getBoolean("joined");
                JSONArray messages = state.getJSONArray("messages");
                if (messages.length() > 1) throw new IllegalStateException("Unexpected messages");
                String answer = null;
                long next = after;
                if (messages.length() == 1) {
                    JSONObject message = messages.getJSONObject(0);
                    next = message.getLong("seq");
                    if (!"answer".equals(message.getString("type")) || next <= after || !networkApproved) throw new IllegalStateException("Unexpected answer");
                    String opened = AgentSignalCrypto.open(signalKey, id, deadline, "answer", message.getString("iv"), message.getString("ciphertext"));
                    answer = validateEnvelope(opened, id, deadline, "answer").toString();
                }
                String finalAnswer = answer;
                long nextCursor = next;
                main.post(() -> {
                    if (current != generation) return;
                    cursor = nextCursor;
                    if (joined && waitingForPeer) {
                        waitingForPeer = false; pendingPeer = true; inviteToken = null;
                        if (!peer.requestHostConnection(id, deadline, stunServer)) { stop(); return; }
                    }
                    if (finalAnswer != null && !peer.applyAnswer(finalAnswer)) { stop(); return; }
                    viewerBackoff = 3500;
                    main.postDelayed(() -> poll(current), viewerMode ? 3500 + (long)(Math.random()*500) : 2000);
                });
            } catch (Exception failure) {
                if (viewerMode && failure instanceof HttpStatus && ((HttpStatus)failure).code == 429) {
                    main.post(() -> { if (current == generation) { viewerBackoff = Math.min(10_000, viewerBackoff * 2); main.postDelayed(() -> poll(current), viewerBackoff); } });
                } else fail(current);
            }
        });
    }

    private void fail(long current) {
        main.post(() -> { if (generation == current) { publishState("failed"); stop(); } });
    }

    private void deleteRoom(String origin, String id, String token) {
        network.execute(() -> { try { pacedRequest(origin, "DELETE", "/v1/rooms/" + id, token, null); } catch (Exception ignored) { } });
    }

    private static JSONObject validateEnvelope(String raw, String room, long deadline, String type) throws Exception {
        JSONObject value = new JSONObject(raw);
        String sdp = value.getString("sdp");
        if (value.length() != 5 || value.getInt("version") != 1 || !type.equals(value.getString("type")) || !room.equals(value.getString("session")) || value.getLong("expires") != deadline || deadline <= System.currentTimeMillis() || !sdp.startsWith("v=0") || sdp.getBytes(StandardCharsets.UTF_8).length > 12000) throw new IllegalArgumentException("Invalid envelope");
        return value;
    }

    private JSONObject pacedRequest(String origin, String method, String path, String token, JSONObject body) throws Exception {
        if (viewerMode) {
            long delay = nextViewerRequestAt - android.os.SystemClock.elapsedRealtime();
            if (delay > 0) Thread.sleep(delay);
            nextViewerRequestAt = android.os.SystemClock.elapsedRealtime() + 1500;
        }
        return request(origin, method, path, token, body);
    }

    private static final class HttpStatus extends java.io.IOException {
        final int code;
        HttpStatus(int code) { super("Rendezvous HTTP " + code); this.code = code; }
    }

    private static JSONObject request(String origin, String method, String path, String token, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + path).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(8000); connection.setReadTimeout(8000);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Cache-Control", "no-store");
        if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            byte[] encoded = body.toString().getBytes(StandardCharsets.UTF_8);
            if (encoded.length > 17000) throw new IllegalArgumentException("Request too large");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            try (java.io.OutputStream output = connection.getOutputStream()) { output.write(encoded); }
        }
        try {
            int code = connection.getResponseCode();
            if (code / 100 != 2) throw new HttpStatus(code);
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream result = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096]; int count;
                while ((count = input.read(buffer)) != -1) { if (result.size() + count > 20000) throw new IllegalStateException("Response too large"); result.write(buffer, 0, count); }
                return new JSONObject(result.toString("UTF-8"));
            }
        } finally { connection.disconnect(); }
    }

    private static void requireMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Use AgentRendezvous on the main thread");
    }
}
