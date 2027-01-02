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
        default boolean onSurface(JSONObject surface) { return false; }
        default boolean onDecision(String source, JSONArray options) { return false; }
        default android.view.View canvas() { return null; }
        default boolean browserVisible() { return true; }
        default boolean onCanvasAction(String type, String message) { return false; }
        default void onAgentContent(String activity) { }
        default JSONObject onCanvasState() { return new JSONObject(); }
        default void onBackgroundMessage(String message) { }
        default void onViewerMessage(String packet) { }
        default void onPairingPermissions() { }
        default void onHarnessProfile(HarnessProfile profile) { }
    }

    public interface BackgroundLifecycle {
        default boolean prepare(Activity activity, AgentRendezvous session) { return false; }
        default void attention(AgentRendezvous session, String type, String message, java.util.function.Consumer<Boolean> reply) { reply.accept(false); }
        default boolean held(AgentRendezvous session) { return false; }
        default void release(AgentRendezvous session) { }
        default void retryRevocation(Context context) { }
        default boolean notificationsVisible(Context context) { return true; }
    }

    private static AgentRendezvous shared;
    private boolean resumingUpdate;
    private final Context context;
    private final BackgroundLifecycle background;
    private final boolean viewerMode;
    private Listener listener;
    private Activity attachedActivity;
    private String currentState = "stopped";
    private String pendingCloseReason;
    private HarnessProfile harnessProfile;
    private String pendingAttentionMessage;
    private final AgentPeer peer;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    private final ExecutorService diagnostics = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(16));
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
    private int diagnosticsSent;
    private JSONObject pairingCandidate, pairing;
    private final AgentPairingStore pairingStore;
    private long pairingEpoch;
    private long lastPairContact;
    private long nextPairPollAt;
    private String attemptedRoom;
    private boolean pairPollInFlight;
    private boolean pairApprovalPending;
    private boolean recoveringCopiedInvitation;
    private boolean pendingBackgroundWatch;
    private final PendingAgentInvitationStore pendingInvitationStore;
    private final Runnable pairPoll = () -> pollPairing(pairingEpoch);
    private final Runnable leaseWatchdog = this::checkPairLease;
    private static final long PAIR_LEASE_MS = 45_000;

    private AgentRendezvous(Context context, BackgroundLifecycle background) { this(context, background, false); }

    private AgentRendezvous(Context context, BackgroundLifecycle background, boolean viewerMode) {
        this.context = context.getApplicationContext();
        this.background = background;
        this.viewerMode = viewerMode;
        peer = new AgentPeer(context, this, viewerMode);
        pairingStore = new AgentPairingStore(context);
        pendingInvitationStore = new PendingAgentInvitationStore(context);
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
        listener.onHarnessProfile(shared.harnessProfile);
        listener.onState(shared.currentState);
        return shared;
    }

    boolean keepsSession() { return peer.keepsSession(); }
    public boolean backgroundAllowed() { return peer.retainsBackground() && authorizationActive(); }
    boolean hasPendingRevocation() { return !viewerMode && pairingStore.hasPendingRevocation(); }
    boolean revocationUnresolved() { return hasPendingRevocation() && (pairingStore.hasUnresolvedRevocation() || pairingStore.readPendingRevocation() == null); }

    @Override public boolean authorizationActive() {
        return pairing == null || (lastPairContact > 0
            && android.os.SystemClock.elapsedRealtime() - lastPairContact < PAIR_LEASE_MS && pairingPermissions());
    }

    private void recordPairContact(long contactedAt) {
        lastPairContact = contactedAt;
        main.removeCallbacks(leaseWatchdog);
        main.postDelayed(leaseWatchdog, Math.max(0, PAIR_LEASE_MS - (android.os.SystemClock.elapsedRealtime() - contactedAt)));
    }

    private void checkPairLease() {
        if (pairing == null) return;
        if (!authorizationActive()) {
            if (approved || base != null || pendingPeer) transportFailed();
        } else {
            main.postDelayed(leaseWatchdog, PAIR_LEASE_MS - (android.os.SystemClock.elapsedRealtime() - lastPairContact));
        }
    }

    static void revocationConfirmed() {
        requireMain();
        if (shared != null && "pairing-revoking".equals(shared.currentState) && !shared.hasPendingRevocation())
            shared.publishState("stopped");
    }
    boolean hasPairing() { return pairing != null; }

    private boolean pairingPermissions() {
        return context.getSharedPreferences("chat.dclaze.tether.browser.MainActivity", Context.MODE_PRIVATE).getBoolean("agentBackgroundAttention", false)
            && android.provider.Settings.canDrawOverlays(context)
            && context.getSystemService(android.app.NotificationManager.class).areNotificationsEnabled()
            && background.notificationsVisible(context);
    }

    private static boolean validPair(JSONObject value) {
        return value != null && value.optString("origin").equals(BuildConfig.AGENT_SIGNALING_ORIGIN.replaceFirst("/$", ""))
            && value.optString("pairId").matches("[A-Za-z0-9_-]{22}")
            && value.optString("phoneToken").matches("[A-Za-z0-9_-]{43}")
            && value.optString("pairKey").matches("[A-Za-z0-9_-]{43}");
    }

    private boolean loadPairing() {
        JSONObject saved = pairingStore.read();
        if (viewerMode || !validPair(saved)) return false;
        if (!pairingPermissions()) {
            pairing = saved;
            stop();
            return false;
        }
        pairing = saved;
        pairingEpoch++;
        lastPairContact = 0;
        return true;
    }

    static JSONObject createUpdateRoom(String origin) throws Exception {
        return request(origin, "POST", "/v1/rooms", null, new JSONObject().put("lifetimeSeconds", 600));
    }

    static AgentRendezvous resumeAfterUpdate(Context context) {
        requireMain();
        if (shared == null || shared.closed) shared = new AgentRendezvous(context, AgentSessionService.backgroundLifecycle());
        return !shared.foreground && shared.restoreUpdate() ? shared : null;
    }

    private boolean restoreUpdate() {
        if (viewerMode || pairing != null || base != null || !"stopped".equals(currentState)
            || !UpdateContinuation.pending(context) || hasPendingRevocation() || pairingStore.read() != null) return false;
        JSONObject saved = UpdateContinuation.take(context);
        if (saved == null) return false;
        base = saved.optString("origin");
        room = saved.optString("id");
        key = saved.optString("key");
        hostToken = saved.optString("hostToken");
        expires = saved.optLong("expiresAt");
        stunServer = BuildConfig.AGENT_STUN_SERVER.isEmpty() ? null : BuildConfig.AGENT_STUN_SERVER;
        resumingUpdate = waitingForPeer = true;
        publishState("connecting");
        poll(++generation);
        return true;
    }

    static AgentRendezvous restoreFromService(Context context, BackgroundLifecycle background) {
        requireMain();
        if (shared == null || shared.closed) shared = new AgentRendezvous(context, background);
        if (shared.hasPendingRevocation()) {
            background.retryRevocation(context);
            return null;
        }
        if (shared.pairing != null || shared.loadPairing()) return shared;
        return null;
    }

    static AgentRendezvous restorePendingFromService(Context context, BackgroundLifecycle background) {
        requireMain();
        if (shared == null || shared.closed) shared = new AgentRendezvous(context, background);
        if (!shared.hasPendingInvitation()) shared.restoreCopiedInvitation();
        return shared.hasPendingInvitation() ? shared : null;
    }

    boolean hasPendingInvitation() {
        return !viewerMode && room != null && !approved && (waitingForPeer || pendingPeer)
            && BrokerDeadline.live(expires);
    }

    long pendingInvitationDeadline() { return hasPendingInvitation() ? BrokerDeadline.localDeadline(expires) : 0; }
    boolean pendingNeedsBackgroundAlert() { return hasPendingInvitation() && pendingPeer && !foreground; }
    boolean pendingBackgroundWatchStarted() { return pendingBackgroundWatch; }
    void expirePendingInvitation() { if (unapprovedInviteExpired()) stopWithState("invite-expired"); }

    void beginPairingResume() {
        requireMain();
        if (pairing != null) {
            publishState("pairing-waiting");
            schedulePairPoll(0);
        }
    }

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
        // A copied invitation and its unapproved claim can outlive one Activity.
        // The room deadline still bounds its lifetime, and no transport is
        // created until the owner returns to approve it.
        boolean awaitingOwner = (waitingForPeer || pendingPeer) && !approved && BrokerDeadline.live(expires);
        if (!resumingUpdate && !peer.retainsBackground() && !peer.pausedForReturn() && pairing == null && !peer.isPairingSetup() && !awaitingOwner && attachedActivity == null) close();
    }

    @Override public HarnessProfile harnessProfile() { return harnessProfile; }

    private void updateHarnessProfile(HarnessProfile profile) {
        harnessProfile = profile;
        if (listener != null) listener.onHarnessProfile(profile);
    }

    static boolean hasHarnessConnectionState(String state) {
        return "approval-pending".equals(state) || "connecting".equals(state) || state.startsWith("connected:");
    }

    private void publishState(String state) {
        switch (state) {
            case "invite-ready": diagnostic("ready"); break;
            case "invite-copied": diagnostic("copied"); break;
            case "approval-pending": diagnostic("pending"); break;
            case "connecting": case "failed":
                diagnostic(state); break;
            default: break;
        }
        if (!hasHarnessConnectionState(state) && !"pairing-connecting".equals(state)) updateHarnessProfile(null);
        currentState = state;
        if (listener != null) listener.onState(state);
        if ("approval-pending".equals(state) && !foreground && pendingPeer) PendingAgentRequestService.alert(this);
    }

    @Override public boolean prepareBackgroundRestore() {
        return attachedActivity != null && foreground && background.prepare(attachedActivity, this);
    }

    @Override public void backgroundAttention(String type, String message, java.util.function.Consumer<Boolean> reply) {
        long current = generation;
        background.attention(this, type, message, allowed -> {
            if (allowed && current == generation && authorizationActive() && "jolt_message".equals(type)) {
                if (foreground && listener != null) listener.onBackgroundMessage(message);
                else pendingAttentionMessage = message;
            }
            reply.accept(allowed && current == generation && authorizationActive());
        });
    }

    public void revokeBackgroundRestore() {
        if (pairing != null || background.held(this)) stopByOwner();
    }

    public boolean start(String httpsOrigin) {
        return start(httpsOrigin, null);
    }

    public boolean start(String httpsOrigin, String stunUrl) {
        requireMain();
        if (base != null || closed || pairing != null) return false;
        if (!AgentPeer.validStun(stunUrl)) return false;
        try {
            URI uri = new URI(httpsOrigin);
            String path = uri.getRawPath();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null || path == null || path.length() > 128 || !path.matches("(?:/[A-Za-z0-9._~-]+)*/?") || path.matches(".*/\\.{1,2}(/.*)?")) return false;
            if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            base = new URI("https", null, uri.getHost(), uri.getPort(), path, null, null).toString();
        } catch (Exception invalid) { return false; }
        stunServer = stunUrl;
        diagnosticsSent = 0;
        long current = ++generation;
        String origin = base;
        publishState("creating-room");
        network.execute(() -> {
            try {
                JSONObject body = viewerMode ? new JSONObject() : new JSONObject().put("lifetimeSeconds", 600);
                JSONObject created;
                try { created = pacedRequest(origin, "POST", "/v1/rooms", null, body); }
                catch (HttpStatus failure) {
                    // An older broker rejects the option before creating a room.
                    // Never retry an ambiguous error or a successful creation.
                    if (viewerMode || failure.code != 400) throw failure;
                    created = pacedRequest(origin, "POST", "/v1/rooms", null, new JSONObject());
                }
                String id = created.getString("id"), token = created.getString("hostToken"), invitation = created.getString("inviteToken");
                long deadline = created.getLong("expiresAt");
                if (!id.matches("[A-Za-z0-9_-]{22}") || !token.matches("[A-Za-z0-9_-]{43}") || !invitation.matches("[A-Za-z0-9_-]{43}") || !BrokerDeadline.plausible(deadline, System.currentTimeMillis(), 605000)) throw new IllegalArgumentException("Invalid room");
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
        if (viewerMode || closed || !foreground || base != null || pairing != null || !("stopped".equals(currentState) || "invite-expired".equals(currentState) || "pairing-revoking".equals(currentState))) return false;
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
            if ((invite.length() != 6 && invite.length() != 9) || !"agent-host".equals(invite.getString("role")) || !origin.equals(invite.getString("origin"))) return false;
            if (invite.length() == 9 && (!validPair(invite) || hasPendingRevocation())) return false;
            id = invite.getString("id"); token = invite.getString("hostToken"); signalKey = invite.getString("key");
            deadline = invite.getLong("expiresAt");
            if (!id.matches("[A-Za-z0-9_-]{22}") || !token.matches("[A-Za-z0-9_-]{43}") || !signalKey.matches("[A-Za-z0-9_-]{43}")
                || !BrokerDeadline.plausible(deadline, System.currentTimeMillis(), 605000)) return false;
            if (invite.length() == 9) pairingCandidate = new JSONObject().put("origin", origin)
                .put("pairId", invite.getString("pairId")).put("phoneToken", invite.getString("phoneToken")).put("pairKey", invite.getString("pairKey"));
        } catch (Exception invalid) { return false; }
        String stun = BuildConfig.AGENT_STUN_SERVER.isEmpty() ? null : BuildConfig.AGENT_STUN_SERVER;
        if (!AgentPeer.validStun(stun)) { pairingCandidate = null; return false; }
        base = origin;
        stunServer = stun;
        long current = ++generation;
        publishState("creating-room");
        network.execute(() -> {
            try {
                JSONObject state = pacedRequest(origin, "GET", "/v1/rooms/" + id + "/state?after=0", token, null);
                if (state.getLong("expiresAt") != deadline || !state.getBoolean("joined") || state.getBoolean("approved")
                    || state.getJSONArray("messages").length() != 0 || !BrokerDeadline.live(deadline)) throw new IllegalArgumentException("Invalid room");
                HarnessProfile profile = HarnessProfile.read(state.optJSONObject("harness"), signalKey, id, deadline);
                main.post(() -> {
                    if (current != generation) return;
                    room = id; hostToken = token; key = signalKey; expires = deadline;
                    updateHarnessProfile(profile);
                    pendingPeer = true;
                    if (!peer.requestHostConnection(id, deadline, stunServer)) { stop(); return; }
                    main.postDelayed(() -> poll(current), 2000);
                });
            } catch (Exception failure) { fail(current); }
        });
        return true;
    }

    long inviteExpiry() {
        requireMain();
        return waitingForPeer ? expires : 0;
    }

    static final String INVITATION_PROMPT = "Please connect to my Tether using the private invitation below. Use tether_connect with the JSON alone in a private file (mode 0600). MCP setup if needed: https://github.com/dclaze/tether/blob/main/webrtc-proof/ANDROID-INTEGRATION.md . Wait for my approval in Tether before taking actions. Keep this invitation private.";

    public boolean copyInvite() {
        requireMain();
        if (!foreground || Build.VERSION.SDK_INT < 33 || room == null || !waitingForPeer || !BrokerDeadline.live(expires)) return false;
        try {
            String invitation = viewerMode ? viewerLink() : privateInvitation();
            if (invitation == null) return false;
            if (!viewerMode && !pendingInvitationStore.write(new JSONObject(invitation).put("hostToken", hostToken))) return false;
            String copied = viewerMode ? invitation : INVITATION_PROMPT + "\n\n" + invitation;
            ClipData clip = ClipData.newPlainText(viewerMode ? "Tether viewer invitation" : "Tether invitation", copied);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
            ClipboardManager clipboard = (ClipboardManager) attachedActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(clip);
            if (!viewerMode) {
                publishState("invite-copied");
                pendingBackgroundWatch = PendingAgentRequestService.start(attachedActivity, this);
            }
            return true;
        } catch (Exception unavailable) {
            if (!viewerMode) pendingInvitationStore.clear();
            return false;
        }
    }

    private void restoreCopiedInvitation() {
        // Only the foreground owner may resume reviewing. This record can never
        // authorize WebRTC and expires at the original broker room deadline.
        JSONObject saved = pendingInvitationStore.read();
        if (saved == null) return;
        String origin = BuildConfig.AGENT_SIGNALING_ORIGIN.replaceFirst("/$", "");
        String id = saved.optString("id"), host = saved.optString("hostToken");
        String invite = saved.optString("inviteToken"), signalKey = saved.optString("key");
        long deadline = saved.optLong("expiresAt");
        long now = System.currentTimeMillis();
        if (saved.length() != 6 || origin.isEmpty() || !origin.equals(saved.optString("origin"))
            || !id.matches("[A-Za-z0-9_-]{22}") || !host.matches("[A-Za-z0-9_-]{43}")
            || !invite.matches("[A-Za-z0-9_-]{43}") || !signalKey.matches("[A-Za-z0-9_-]{43}")
            || deadline <= 0 || deadline > now + 605000 + BrokerDeadline.SKEW_GRACE_MS) {
            pendingInvitationStore.clear();
            return;
        }
        if (!BrokerDeadline.liveAt(deadline, now)) {
            pendingInvitationStore.clear();
            publishState("invite-expired");
            return;
        }
        String stun = BuildConfig.AGENT_STUN_SERVER.isEmpty() ? null : BuildConfig.AGENT_STUN_SERVER;
        if (!AgentPeer.validStun(stun)) { pendingInvitationStore.clear(); return; }
        base = origin; room = id; hostToken = host; inviteToken = invite; key = signalKey; expires = deadline;
        stunServer = stun;
        recoveringCopiedInvitation = true;
        waitingForPeer = true;
        publishState("invite-copied");
        poll(++generation);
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
        if (!foreground || room == null || !waitingForPeer || !BrokerDeadline.live(expires)
                || (viewerMode && expires <= System.currentTimeMillis())) return null;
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
        diagnostic("foreground");
        foreground = true;
        PendingAgentRequestService.clearAlert(this);
        peer.onForeground();
        UpdateResumeService.release(this);
        if (hasPendingRevocation()) {
            background.retryRevocation(context);
            if ("stopped".equals(currentState)) publishState("pairing-revoking");
        } else if (!viewerMode && pairing == null && "stopped".equals(currentState) && attachedActivity != null) {
            if (!loadPairing() && base == null && "stopped".equals(currentState) && !restoreUpdate()) restoreCopiedInvitation();
        }
        if (pairing != null) {
            if (!pairingPermissions()) stop();
            else if (background.held(this)) schedulePairPoll(0);
            else if (attachedActivity != null && background.prepare(attachedActivity, this)) beginPairingResume();
            else suspendService();
        }
        if (listener != null && pendingAttentionMessage != null) {
            listener.onBackgroundMessage(pendingAttentionMessage);
            pendingAttentionMessage = null;
        }
    }

    public void onBackground() {
        requireMain();
        diagnostic("background");
        foreground = false;
        peer.onBackground();
        if (approved && !peer.retainsBackground() && !peer.pausedForReturn() && pairing == null) stop();
    }

    void reviewPendingConnection() {
        requireMain();
        if (foreground && pendingPeer && !approved) peer.reviewPendingConnection();
    }

    String endNotice() { return peer.endNotice(); }

    /** Cancel only the unapproved room. Persistent pairing and its permissions remain intact. */
    public void cancelPendingInvitation() {
        requireMain();
        if (viewerMode || approved || (!waitingForPeer && !pendingPeer)) return;
        pendingCloseReason = "cancelled";
        resetTransport("cancelled");
        background.release(this);
        publishState(pairing == null ? "stopped" : "pairing-paused");
    }

    public void stopByOwner() {
        requireMain();
        peer.clearEndNotice();
        if (!viewerMode) AgentSelfUpdate.cancelOnRevocation(context);
        if (!viewerMode && !approved) pendingCloseReason = "cancelled";
        stop();
    }

    public void stop() {
        stopWithState("stopped");
    }

    private void stopWithState(String terminalState) {
        requireMain();
        PendingAgentRequestService.release(this);
        diagnostic("stopped");
        JSONObject revoked = pairing;
        if (!viewerMode && revoked != null) AgentSelfUpdate.cancelOnRevocation(context);
        pairing = pairingCandidate = null;
        pairingEpoch++;
        pairApprovalPending = pairPollInFlight = false;
        main.removeCallbacks(pairPoll);
        main.removeCallbacks(leaseWatchdog);
        attemptedRoom = null;
        nextPairPollAt = 0;
        if (revoked != null && !pairingStore.markRevocationPending(revoked)) pairingStore.failClosedRevocation(revoked);
        String reason = PairingClosePolicy.reason(BuildConfig.TEMPORARY_PAIRING_DIAGNOSTICS, viewerMode, approved, terminalState, pendingCloseReason);
        pendingCloseReason = null;
        resetTransport(reason);
        background.release(this);
        if (hasPendingRevocation()) {
            publishState("pairing-revoking");
            background.retryRevocation(context);
        } else publishState(terminalState);
    }

    void suspendService() {
        requireMain();
        pairingCandidate = null;
        pairingEpoch++;
        main.removeCallbacks(pairPoll);
        main.removeCallbacks(leaseWatchdog);
        pairApprovalPending = pairPollInFlight = false;
        nextPairPollAt = 0;
        attemptedRoom = null;
        resetTransport();
        publishState(pairing == null ? "stopped" : "pairing-paused");
    }

    private void resetTransport() { resetTransport(null); }

    private void resetTransport(String closeReason) {
        UpdateResumeService.release(this);
        resumingUpdate = false;
        ++generation;
        if (!viewerMode) pendingInvitationStore.clear();
        String origin = base, id = room, token = hostToken;
        base = room = hostToken = inviteToken = key = null;
        stunServer = null;
        expires = cursor = 0;
        waitingForPeer = pendingPeer = approved = networkApproved = recoveringCopiedInvitation = false;
        pendingAttentionMessage = null;
        peer.stop();
        if (origin != null && id != null && token != null) {
            if (closeReason != null) closeRoom(origin, id, token, closeReason);
            else deleteRoom(origin, id, token);
        }
    }

    private boolean unapprovedInviteExpired() {
        return !viewerMode && pairing == null && !approved && (waitingForPeer || pendingPeer)
            && expires > 0 && !BrokerDeadline.live(expires);
    }

    private void transportFailed() {
        if (pairing == null || pairApprovalPending) {
            stopWithState(unapprovedInviteExpired() ? "invite-expired" : "stopped");
            return;
        }
        resetTransport();
        publishState("pairing-waiting");
        schedulePairPoll(0);
    }

    public void close() { requireMain(); if (!closed) { stop(); peer.close(); closed = true; if (shared == this) shared = null; } }

    @Override public boolean durablePairOffered() {
        return validPair(pairingCandidate);
    }

    @Override public boolean durablePairAvailable() { return durablePairOffered() && pairingPermissions(); }

    @Override public void requestPairingPermissions() {
        if (listener != null) listener.onPairingPermissions(); else peer.finishPairingSetup();
    }

    void finishPairingSetup() { requireMain(); peer.finishPairingSetup(); }

    @Override public boolean onDurableGrant() {
        requireMain();
        if (!durablePairAvailable() || !background.held(this) || !pairingStore.write(pairingCandidate)) return false;
        pairing = pairingCandidate;
        attemptedRoom = room;
        pairingCandidate = null;
        pairingEpoch++;
        pairApprovalPending = true;
        recordPairContact(android.os.SystemClock.elapsedRealtime());
        return true;
    }

    private void schedulePairPoll(long delay) {
        main.removeCallbacks(pairPoll);
        if (pairing != null && !pairApprovalPending && !pairPollInFlight)
            main.postDelayed(pairPoll, Math.max(delay, nextPairPollAt - android.os.SystemClock.elapsedRealtime()));
    }

    private void pollPairing(long epoch) {
        if (pairing == null || pairingEpoch != epoch || pairPollInFlight || pairApprovalPending) return;
        if (!pairingPermissions()) { stop(); return; }
        if (!background.held(this)) { suspendService(); return; }
        JSONObject grant = pairing;
        pairPollInFlight = true;
        nextPairPollAt = android.os.SystemClock.elapsedRealtime() + 15_000;
        network.execute(() -> {
            try {
                JSONObject state = request(grant.getString("origin"), "GET", "/v1/pairs/" + grant.getString("pairId") + "/state", grant.getString("phoneToken"), null);
                long contactedAt = android.os.SystemClock.elapsedRealtime();
                boolean allowed = state.getBoolean("approved");
                JSONObject offer = state.optJSONObject("offer");
                JSONObject invitation = offer == null ? null : decodePairOffer(grant, offer);
                main.post(() -> {
                    if (epoch != pairingEpoch) return;
                    pairPollInFlight = false;
                    if (!allowed) { stop(); return; }
                    recordPairContact(contactedAt);
                    if (!authorizationActive()) { checkPairLease(); schedulePairPoll(0); return; }
                    if (invitation != null && !approved && base == null) resumePairRoom(invitation);
                    schedulePairPoll(15_000);
                });
            } catch (Exception failure) {
                main.post(() -> {
                    if (epoch != pairingEpoch) return;
                    pairPollInFlight = false;
                    if (failure instanceof HttpStatus && (((HttpStatus)failure).code == 403 || ((HttpStatus)failure).code == 404)) { stop(); return; }
                    checkPairLease();
                    schedulePairPoll(15_000);
                });
            }
        });
    }

    static JSONObject decodePairOffer(JSONObject grant, JSONObject offer) throws Exception {
        String id = offer.getString("id");
        long deadline = offer.getLong("expiresAt");
        if (!id.matches("[A-Za-z0-9_-]{22}") || !BrokerDeadline.plausible(deadline, System.currentTimeMillis(), 605000)) throw new IllegalArgumentException("Invalid room");
        byte[] iv = java.util.Base64.getUrlDecoder().decode(offer.getString("iv"));
        byte[] ciphertext = java.util.Base64.getUrlDecoder().decode(offer.getString("ciphertext"));
        byte[] secret = java.util.Base64.getUrlDecoder().decode(grant.getString("pairKey"));
        if (iv.length != 12 || secret.length != 32 || ciphertext.length < 16 || ciphertext.length > 4096) throw new IllegalArgumentException("Invalid offer");
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(secret, "AES"), new javax.crypto.spec.GCMParameterSpec(128, iv));
        String aad = new JSONArray().put("tether-pair-v1").put(grant.getString("pairId")).put(id).put(deadline).toString();
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        JSONObject invite = new JSONObject(new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8));
        if (invite.length() != 6 || !"agent-host".equals(invite.getString("role")) || !grant.getString("origin").equals(invite.getString("origin"))
            || !id.equals(invite.getString("id")) || deadline != invite.getLong("expiresAt")
            || !invite.getString("hostToken").matches("[A-Za-z0-9_-]{43}") || !invite.getString("key").matches("[A-Za-z0-9_-]{43}")) throw new IllegalArgumentException("Invalid host invite");
        return invite;
    }

    private void resumePairRoom(JSONObject invite) {
        String id = invite.optString("id");
        if (id.equals(attemptedRoom) || !authorizationActive() || !pairingPermissions() || !background.held(this)) return;
        attemptedRoom = id;
        String origin = invite.optString("origin"), token = invite.optString("hostToken");
        long deadline = invite.optLong("expiresAt");
        if (!BrokerDeadline.live(deadline)) return;
        long current = ++generation;
        base = origin;
        publishState("pairing-connecting");
        network.execute(() -> {
            try {
                JSONObject state = request(origin, "GET", "/v1/rooms/" + id + "/state?after=0", token, null);
                if (state.getLong("expiresAt") != deadline || !state.getBoolean("joined") || state.getBoolean("approved")
                    || state.getJSONArray("messages").length() != 0 || !BrokerDeadline.live(deadline)) throw new IllegalArgumentException("Invalid room");
                HarnessProfile profile = HarnessProfile.read(state.optJSONObject("harness"), invite.optString("key"), id, deadline);
                main.post(() -> {
                    if (current != generation || pairing == null || !authorizationActive()) return;
                    room = id; hostToken = token; key = invite.optString("key"); expires = deadline;
                    updateHarnessProfile(profile);
                    stunServer = BuildConfig.AGENT_STUN_SERVER.isEmpty() ? null : BuildConfig.AGENT_STUN_SERVER;
                    pendingPeer = true;
                    if (!peer.resumePairedHost(id, deadline, stunServer)) { transportFailed(); return; }
                    main.postDelayed(() -> poll(current), 2000);
                });
            } catch (Exception failure) { fail(current); }
        });
    }

    boolean sendViewerChoice(String participantId, String name, String option) { requireMain(); return peer.sendViewerChoice(participantId, name, option); }

    public boolean sendSuggestion(String suggestion) { requireMain(); return peer.sendSuggestion(suggestion); }

    @Override public void onHostApproved() {
        requireMain();
        if (room == null || !pendingPeer || !BrokerDeadline.live(expires)) { stop(); return; }
        PendingAgentRequestService.release(this);
        if (!viewerMode) pendingInvitationStore.clear();
        diagnostic("approval-selected");
        approved = true;
        if (!viewerMode) publishState("connecting");
        long current = generation;
        String origin = base, id = room, token = hostToken;
        JSONObject initialPair = pairApprovalPending ? pairing : null;
        long epoch = pairingEpoch;
        diagnostic("approval-requested");
        network.execute(() -> {
            try {
                if (initialPair != null) {
                    JSONObject confirmed = request(initialPair.getString("origin"), "POST", "/v1/pairs/" + initialPair.getString("pairId") + "/approve", initialPair.getString("phoneToken"), new JSONObject());
                    if (!confirmed.getBoolean("approved")) throw new IllegalStateException("Pair approval failed");
                    long contactedAt = android.os.SystemClock.elapsedRealtime();
                    main.post(() -> {
                        if (epoch == pairingEpoch) {
                            pairApprovalPending = false;
                            recordPairContact(contactedAt);
                            schedulePairPoll(15_000);
                        }
                    });
                }
                JSONObject result = pacedRequest(origin, "POST", "/v1/rooms/" + id + "/approve", token, new JSONObject());
                if (!result.optBoolean("approved") || current != generation) throw new IllegalStateException("Approval failed");
                networkApproved = true;
                main.post(() -> { if (current == generation) diagnostic("approval-ack"); });
            } catch (Exception failure) { main.post(() -> { if (current == generation) diagnostic("approval-failed"); }); fail(current); }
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
                main.post(() -> { if (current == generation) diagnostic("offer-sent"); });
            } catch (Exception failure) { main.post(() -> { if (current == generation) diagnostic("offer-failed"); }); fail(current); }
        });
    }

    @Override public void onAnswer(String ignored) { }
    @Override public boolean onSurface(JSONObject surface) { return listener != null && listener.onSurface(surface); }
    @Override public boolean onOpenUi(String source) { return listener != null && listener.onOpenUi(source); }
    @Override public boolean onDecision(String source, JSONArray options) { return listener != null && listener.onDecision(source, options); }
    @Override public android.view.View canvas() { return listener == null ? null : listener.canvas(); }
    @Override public boolean browserVisible() { return listener != null && listener.browserVisible(); }
    @Override public boolean onCanvasAction(String type, String message) { return listener != null && listener.onCanvasAction(type, message); }
    @Override public void onAgentContent(String activity) { if (listener != null) listener.onAgentContent(activity); }
    @Override public JSONObject onCanvasState() { return listener == null ? new JSONObject() : listener.onCanvasState(); }
    @Override public void onConnectionRejected(String reason) {
        if (!viewerMode && !approved && ("denied".equals(reason) || "cancelled".equals(reason))) pendingCloseReason = reason;
    }
    @Override public void onState(String state) {
        if ("stopped".equals(state)) {
            if (pendingPeer || approved) transportFailed();
        } else if (state.startsWith("connected:")) {
            if (currentState.startsWith("connected:")) { publishState(state); return; }
            resumingUpdate = false;
            generation++;
            String origin = base, id = room, token = hostToken;
            base = room = hostToken = inviteToken = key = null;
            waitingForPeer = false;
            networkApproved = false;
            if (origin != null && id != null && token != null) deleteRoom(origin, id, token);
            publishState(state);
            schedulePairPoll(15_000);
        } else publishState(state);
    }

    private void poll(long current) {
        if (current != generation || room == null) return;
        if (!BrokerDeadline.live(expires)) { transportFailed(); return; }
        String origin = base, id = room, token = hostToken, signalKey = key;
        long deadline = expires, after = cursor;
        boolean verifyingCopiedInvitation = recoveringCopiedInvitation;
        network.execute(() -> {
            try {
                JSONObject state = pacedRequest(origin, "GET", "/v1/rooms/" + id + "/state?after=" + after, token, null);
                if (state.getLong("expiresAt") != deadline) throw new IllegalStateException("Expiry mismatch");
                boolean joined = state.getBoolean("joined");
                JSONArray messages = state.getJSONArray("messages");
                if (verifyingCopiedInvitation && (state.getBoolean("approved") || messages.length() != 0)) {
                    throw new IllegalStateException("Restored invitation is no longer unapproved");
                }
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
                HarnessProfile profile = !viewerMode && joined ? HarnessProfile.read(state.optJSONObject("harness"), signalKey, id, deadline) : null;
                String finalAnswer = answer;
                long nextCursor = next;
                main.post(() -> {
                    if (current != generation) return;
                    recoveringCopiedInvitation = false;
                    cursor = nextCursor;
                    if (joined && waitingForPeer) {
                        waitingForPeer = false; pendingPeer = true; inviteToken = null;
                        updateHarnessProfile(profile);
                        if (resumingUpdate) {
                            if (!UpdateContinuation.live(deadline) || !peer.resumeHost(id, deadline, stunServer, false)) {
                                transportFailed(); return;
                            }
                        } else if (!peer.requestHostConnection(id, deadline, stunServer)) { transportFailed(); return; }
                    }
                    if (finalAnswer != null) {
                        diagnostic("answer-received");
                        if (!peer.applyAnswer(finalAnswer)) { transportFailed(); return; }
                    }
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
        main.post(() -> { if (generation == current) { if (!viewerMode && !approved && !unapprovedInviteExpired()) pendingCloseReason = "error"; if (pairApprovalPending) { stop(); } else { if (!unapprovedInviteExpired()) publishState("failed"); transportFailed(); } } });
    }

    private void closeRoom(String origin, String id, String token, String reason) {
        network.execute(() -> {
            try { pacedRequest(origin, "POST", "/v1/rooms/" + id + "/close", token, new JSONObject().put("reason", reason)); }
            catch (Exception ignored) {
                // Older brokers lack close receipts; preserve immediate denial.
                try { pacedRequest(origin, "DELETE", "/v1/rooms/" + id, token, null); } catch (Exception ignoredAgain) { }
            }
        });
    }

    private void deleteRoom(String origin, String id, String token) {
        network.execute(() -> { try { pacedRequest(origin, "DELETE", "/v1/rooms/" + id, token, null); } catch (Exception ignored) { } });
    }

    // Send only fixed lifecycle codes; no exception strings, page content,
    // invitation capabilities, URLs, identifiers, or user-supplied text.
    private void diagnostic(String event) {
        if (!BuildConfig.TEMPORARY_PAIRING_DIAGNOSTICS || viewerMode || room == null || hostToken == null
                || base == null || diagnosticsSent >= 16) return;
        diagnosticsSent++;
        String origin = base, id = room, token = hostToken;
        diagnostics.execute(() -> {
            try { request(origin, "POST", "/v1/rooms/" + id + "/diagnostics", token, new JSONObject().put("event", event)); }
            catch (Exception ignored) { }
        });
    }

    private static JSONObject validateEnvelope(String raw, String room, long deadline, String type) throws Exception {
        JSONObject value = new JSONObject(raw);
        String sdp = value.getString("sdp");
        if (value.length() != 5 || value.getInt("version") != 1 || !type.equals(value.getString("type")) || !room.equals(value.getString("session")) || value.getLong("expires") != deadline || !BrokerDeadline.live(deadline) || !sdp.startsWith("v=0") || sdp.getBytes(StandardCharsets.UTF_8).length > 12000) throw new IllegalArgumentException("Invalid envelope");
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

    static boolean revokePairRequest(JSONObject tombstone) {
        if (tombstone == null || !BuildConfig.AGENT_SIGNALING_ORIGIN.replaceFirst("/$", "").equals(tombstone.optString("origin"))
            || !tombstone.optString("pairId").matches("[A-Za-z0-9_-]{22}")
            || !tombstone.optString("phoneToken").matches("[A-Za-z0-9_-]{43}")) return false;
        try {
            return request(tombstone.optString("origin"), "DELETE", "/v1/pairs/" + tombstone.optString("pairId"), tombstone.optString("phoneToken"), null).optBoolean("ended");
        } catch (Exception failure) {
            return failure instanceof HttpStatus && ((HttpStatus) failure).code == 404;
        }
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
