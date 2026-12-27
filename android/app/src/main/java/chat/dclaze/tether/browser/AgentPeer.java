package chat.dclaze.tether.browser;

import android.app.Activity;
import android.content.Context;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

public final class AgentPeer {
    public interface Listener {
        void onAnswer(String privateAnswerJson);
        void onState(String state);
        boolean onOpenUi(String source);
        default boolean onSurface(JSONObject surface) { return false; }
        default boolean onDecision(String source, org.json.JSONArray options) { return false; }
        default View canvas() { return null; }
        default boolean browserVisible() { return true; }
        default boolean onCanvasAction(String type, String message) { return false; }
        default void onAgentContent(String activity) { }
        default JSONObject onCanvasState() { return new JSONObject(); }
        default void onHostApproved() { }
        default boolean authorizationActive() { return true; }
        default boolean durablePairOffered() { return false; }
        default boolean durablePairAvailable() { return false; }
        default void requestPairingPermissions() { }
        default boolean onDurableGrant() { return false; }
        default boolean prepareBackgroundRestore() { return false; }
        default void backgroundAttention(String type, String message, java.util.function.Consumer<Boolean> reply) { reply.accept(false); }
        default void onOffer(String privateOfferJson) { }
        default void onViewerMessage(String packet) { }
        default HarnessProfile harnessProfile() { return null; }
        default void onConnectionRejected(String reason) { }
    }

    private static final String ORIGIN = "https://tether-peer.invalid";
    private static final String PAGE = ORIGIN + "/assets/agent-peer/index.html";
    private final Context context;
    private Activity activity;
    private WebView browser;
    private final Listener listener;
    private final boolean viewerMode;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> requestIds = new LinkedHashSet<>();
    private WebView transport;
    private AlertDialog dialog;
    private boolean foreground;
    private boolean connected;
    private boolean sessionControl;
    private boolean backgroundRestore;
    private boolean paused;
    private boolean keepOnSwitch;
    private UpdateContinuation updating;
    boolean keepsSession() { return keepOnSwitch; }
    private String endNotice;
    String endNotice() { return endNotice; }
    void clearEndNotice() { endNotice = null; }
    private void endWithNotice(String reason) {
        endNotice = reason;
        stop();
    }

    boolean pausedForReturn() { return paused; }
    private boolean viewerRetention;
    private long uiEpoch;
    private long expires;
    private long generation;
    private long lastRequestAt;
    private String session;
    private String stunServer;
    private JSONObject pendingOffer;
    private boolean pendingHost;
    private boolean pairingSetup;
    private Boolean pendingAskEachTime;
    private String frame;
    private String frameUrl;
    private int frameWidth;
    private int frameHeight;

    public AgentPeer(Context context, Listener listener) { this(context, listener, false); }

    AgentPeer(Context context, Listener listener, boolean viewerMode) {
        this.viewerMode = viewerMode;
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public AgentPeer(Activity activity, WebView browser, Listener listener) {
        this(activity.getApplicationContext(), listener);
        attach(activity, browser);
    }

    public void attach(Activity activity, WebView browser) {
        requireMainThread();
        this.activity = activity;
        this.browser = browser;
        uiEpoch++;
        transfer = null;
        frame = frameUrl = null;
        if (transport != null && transport.getParent() == null) activity.addContentView(transport, new FrameLayout.LayoutParams(1, 1));
    }

    public boolean retainsBackground() { return viewerMode ? connected && viewerRetention : sessionControl && backgroundRestore && transport != null; }

    void setViewerRetention(boolean retained) { requireMainThread(); if (viewerMode) viewerRetention = retained; }

    public void onForeground() {
        requireMainThread();
        paused = false;
        foreground = true;
        if (pendingOffer != null) showPendingOffer(generation);
    }

    public void onBackground() {
        requireMainThread();
        foreground = false;
        uiEpoch++;
        frame = frameUrl = null;
        if (dialog != null) { AlertDialog previous = dialog; dialog = null; previous.dismiss(); }
        if (pendingOffer != null && transport == null) listener.onState("approval-pending");
        else if (!retainsBackground()) {
            // Keep the channel only. Background actions still require a separate grant.
            if (!viewerMode && keepOnSwitch && transport != null) {
                paused = true;
            } else if (connected && !viewerMode && sessionControl) {
                endWithNotice("Disconnected when you left Tether.");
            } else if (connected && !viewerMode && !sessionControl) {
                endWithNotice("Ask each time ended when you left Tether.");
            } else stop();
        }
        if (transport != null && transport.getParent() instanceof ViewGroup) ((ViewGroup) transport.getParent()).removeView(transport);
    }

    public void detachUi() {
        activity = null;
        browser = null;
    }

    public void close() { stop(); activity = null; browser = null; }

    public boolean requestConnection(String expectedSession, String privateOfferJson) {
        return requestConnection(expectedSession, privateOfferJson, null);
    }

    public boolean requestConnection(String expectedSession, String privateOfferJson, String stunUrl) {
        requireMainThread();
        if ((activity != null && (activity.isFinishing() || activity.isDestroyed())) || pendingOffer != null || transport != null || dialog != null || !validStun(stunUrl) || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return false;
        final JSONObject offer;
        try {
            if (expectedSession == null || expectedSession.isEmpty() || expectedSession.length() > 160 || privateOfferJson == null || privateOfferJson.length() > 100000) return false;
            offer = new JSONObject(privateOfferJson);
            long deadline = offer.getLong("expires");
            long now = System.currentTimeMillis();
            String sdp = offer.getString("sdp");
            if (offer.getInt("version") != 1 || !"offer".equals(offer.getString("type")) || !expectedSession.equals(offer.getString("session")) || !BrokerDeadline.plausible(deadline, now, 605000) || !sdp.startsWith("v=0")) return false;
        } catch (Exception invalid) { return false; }
        session = expectedSession;
        stunServer = stunUrl;
        expires = offer.optLong("expires");
        clearEndNotice();
        pendingOffer = offer;
        long requestGeneration = ++generation;
        listener.onState("approval-pending");
        if (foreground) showPendingOffer(requestGeneration);
        handler.postDelayed(() -> { if (generation == requestGeneration && !connected) stop(); }, Math.min(600000 + BrokerDeadline.SKEW_GRACE_MS, BrokerDeadline.remaining(expires)));
        return true;
    }

    public boolean requestHostConnection(String roomId, long expiresAt) {
        return requestHostConnection(roomId, expiresAt, null);
    }

    public boolean requestHostConnection(String roomId, long expiresAt, String stunUrl) {
        requireMainThread();
        if ((activity != null && (activity.isFinishing() || activity.isDestroyed())) || pendingOffer != null || transport != null || dialog != null || !validStun(stunUrl) || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) || roomId == null || !roomId.matches("[A-Za-z0-9_-]{22}") || !BrokerDeadline.plausible(expiresAt, System.currentTimeMillis(), 605000)) return false;
        session = roomId;
        stunServer = stunUrl;
        expires = expiresAt;
        pendingHost = true;
        clearEndNotice();
        pendingOffer = new JSONObject();
        long requestGeneration = ++generation;
        listener.onState("approval-pending");
        if (foreground) showPendingOffer(requestGeneration);
        handler.postDelayed(() -> { if (generation == requestGeneration && !connected) stop(); }, Math.min(600000 + BrokerDeadline.SKEW_GRACE_MS, BrokerDeadline.remaining(expires)));
        return true;
    }

    public boolean applyAnswer(String privateAnswerJson) {
        requireMainThread();
        try {
            if (transport == null || !mayNegotiate(generation) || session == null || !BrokerDeadline.live(expires) || privateAnswerJson == null || privateAnswerJson.length() > 100000) return false;
            JSONObject answer = new JSONObject(privateAnswerJson);
            if (answer.getInt("version") != 1 || !"answer".equals(answer.getString("type")) || !session.equals(answer.getString("session")) || expires != answer.getLong("expires") || !answer.getString("sdp").startsWith("v=0")) return false;
            transport.evaluateJavascript("window.tetherAgent.applyAnswer(" + answer.toString() + ")", null);
            return true;
        } catch (Exception invalid) { return false; }
    }

    void reviewPendingConnection() {
        requireMainThread();
        showPendingOffer(generation);
    }

    private void showPendingOffer(long requestGeneration) {
        // Android may have removed a dialog window before the owner returns.
        // Keep the verified request reviewable, without granting anything.
        if (dialog != null && !dialog.isShowing()) dialog = null;
        if (pendingOffer == null || dialog != null || pairingSetup || !active(requestGeneration)) return;
        if (viewerMode) {
            dialog = new AlertDialog.Builder(activity).setTitle("Allow viewer?")
                .setMessage("A guest claimed your private invitation. Admit them to view the visible Tether app? They can point and request control. You can grant or revoke browser control separately." + (stunServer == null ? "" : "\n\nSTUN can see your public IP."))
                .setNegativeButton("Deny", (ignored, which) -> stop())
                .setPositiveButton("Allow view-only", (ignored, which) -> allowConnection(requestGeneration, false))
                .setOnCancelListener(ignored -> stop()).create();
            dialog.show();
            return;
        }
        boolean offered = listener.durablePairOffered();
        HarnessProfile profile = listener.harnessProfile();
        android.widget.LinearLayout options = new android.widget.LinearLayout(activity);
        options.setOrientation(android.widget.LinearLayout.VERTICAL);
        options.setPadding(consentDp(24), consentDp(8), consentDp(24), consentDp(8));
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.setDefaultFocusHighlightEnabled(false);
        scroll.addView(options);
        if (profile != null) consentText(options, profile.name + " · Unverified name");
        if (stunServer != null) consentText(options, "stun:stun.l.google.com:19302".equals(stunServer)
            ? "Google sees your IP to connect you." : "The connection service sees your IP.");
        android.content.SharedPreferences preferences = activity.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE);
        android.widget.CheckBox review = consentCheck("Ask each time", pendingAskEachTime != null
            ? pendingAskEachTime : preferences.getBoolean("agentAskEachTime", true));
        options.addView(review);
        android.widget.TextView scope = new android.widget.TextView(activity);
        scope.setTextColor(0xff563f63);
        scope.setPadding(consentDp(8), 0, consentDp(8), consentDp(8));
        options.addView(scope);

        android.widget.LinearLayout sessionOptions = new android.widget.LinearLayout(activity);
        sessionOptions.setOrientation(android.widget.LinearLayout.VERTICAL);
        options.addView(sessionOptions);
        android.widget.CheckBox persistent = consentCheck("Keep this pairing until I revoke it", false);
        android.widget.CheckBox stay = consentCheck("Stay connected across apps and updates",
            preferences.getBoolean("keepSessionOnSwitch", true));
        android.widget.CheckBox background = consentCheck("Allow Jolt messages and sounds",
            preferences.getBoolean("agentBackgroundAttention", preferences.getBoolean("agentRestoreJolt", true)));
        boolean ready = android.provider.Settings.canDrawOverlays(activity)
            && AgentSessionService.notificationsVisible(activity);
        if (offered) {
            if (listener.durablePairAvailable()) {
                sessionOptions.addView(persistent);
            } else {
                android.widget.Button enable = new android.widget.Button(activity);
                enable.setText("Set up background Jolt");
                enable.setAllCaps(false);
                styleMode(enable, false);
                enable.setOnClickListener(view -> {
                    pairingSetup = true;
                    dismissConnectionDialog();
                    listener.requestPairingPermissions();
                });
                sessionOptions.addView(enable);
            }
        } else if (ready) {
            sessionOptions.addView(background);
            background.setVisibility(stay.isChecked() ? View.VISIBLE : View.GONE);
            stay.setOnCheckedChangeListener((button, checked) -> background.setVisibility(checked ? View.VISIBLE : View.GONE));
        }
        Runnable refresh = () -> {
            scope.setText(review.isChecked() ? "Approve each browser action."
                : persistent.isChecked() ? "Allow this machine to reconnect until you revoke access."
                : "Allow browser control until you disconnect.");
            sessionOptions.setVisibility(review.isChecked() ? View.GONE : View.VISIBLE);
        };
        review.setTextSize(17);
        review.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        review.setOnCheckedChangeListener((button, checked) -> {
            pendingAskEachTime = checked;
            if (checked) persistent.setChecked(false);
            refresh.run();
        });
        persistent.setOnCheckedChangeListener((button, checked) -> refresh.run());
        refresh.run();
        Runnable connect = () -> {
            if (!active(requestGeneration) || pendingOffer == null) return;
            dismissConnectionDialog();
            boolean session = !review.isChecked();
            android.content.SharedPreferences.Editor edit = preferences.edit().putBoolean("agentAskEachTime", !session);
            if (!offered) edit.putBoolean("keepSessionOnSwitch", stay.isChecked());
            if (session && !offered && ready && stay.isChecked()) {
                edit.putBoolean("agentBackgroundAttention", background.isChecked())
                    .putBoolean("agentRestoreJolt", background.isChecked());
            }
            edit.apply();
            pendingAskEachTime = null;
            allowConnection(requestGeneration, session, session && offered && persistent.isChecked());
        };
        android.widget.Button details = new android.widget.Button(activity, null, android.R.attr.borderlessButtonStyle);
        details.setAllCaps(false);
        details.setTextColor(0xff5b386f);
        details.setText("How access works");
        options.addView(details);
        android.widget.LinearLayout explanation = new android.widget.LinearLayout(activity);
        explanation.setOrientation(android.widget.LinearLayout.VERTICAL);
        if (!offered) explanation.addView(stay);
        consentText(explanation, "Page access pauses while you’re away. With session control and Agent updates enabled, the same agent can reconnect once after each signed update it starts. Disconnect cancels this. Background Jolt needs separate permission.");
        explanation.setVisibility(View.GONE);
        options.addView(explanation);
        details.setOnClickListener(view -> {
            boolean open = explanation.getVisibility() == View.VISIBLE;
            explanation.setVisibility(open ? View.GONE : View.VISIBLE);
            details.setText(open ? "How access works" : "Hide details");
            if (!open) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
        AlertDialog.Builder consent = new AlertDialog.Builder(activity);
        if (profile != null && profile.avatar != null) {
            consent.setIcon(new android.graphics.drawable.BitmapDrawable(activity.getResources(), profile.avatar));
        }
        JoltOverlayControl.clearPrompt(activity);
        dialog = consent.setTitle("Approve assistant?")
            .setView(scroll)
            .setPositiveButton("Connect", (ignored, which) -> connect.run())
            .setNegativeButton("Deny", (ignored, which) -> { listener.onConnectionRejected("denied"); stop(); })
            .setOnCancelListener(ignored -> { listener.onConnectionRejected("cancelled"); stop(); }).create();
        dialog.show();
        android.graphics.drawable.GradientDrawable panel = new android.graphics.drawable.GradientDrawable();
        panel.setColor(0xfffaf3fe);
        panel.setCornerRadius(consentDp(26));
        if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(panel);
        android.widget.Button accept = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (accept.getParent() instanceof ViewGroup) {
            ViewGroup actions = (ViewGroup) accept.getParent();
            actions.setPadding(consentDp(16), 0, consentDp(16), consentDp(16));
        }
        accept.setAllCaps(false);
        accept.setPadding(consentDp(24), 0, consentDp(24), 0);
        styleMode(accept, true);
        android.widget.Button deny = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        deny.setAllCaps(false);
        deny.setTextColor(0xff563f63);
    }

    private android.widget.CheckBox consentCheck(String label, boolean checked) {
        android.widget.CheckBox box = new android.widget.CheckBox(activity);
        box.setText(label);
        box.setChecked(checked);
        box.setMinHeight(consentDp(48));
        box.setTextColor(0xff442754);
        box.setButtonTintList(android.content.res.ColorStateList.valueOf(0xff5b386f));
        return box;
    }

    private int consentDp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private void dismissConnectionDialog() {
        AlertDialog previous = dialog;
        dialog = null;
        if (previous != null) previous.dismiss();
    }

    private void consentText(android.widget.LinearLayout parent, String copy) {
        android.widget.TextView text = new android.widget.TextView(activity);
        text.setText(copy);
        text.setTextSize(13);
        text.setTextColor(android.graphics.Color.rgb(76, 49, 94));
        text.setPadding(0, consentDp(4), 0, consentDp(4));
        parent.addView(text, new android.widget.LinearLayout.LayoutParams(-1, -2));
    }

    private void styleMode(android.widget.Button button, boolean selected) {
        button.setSelected(selected);
        button.setTextColor(selected ? 0xffffffff : 0xff422753);
        android.graphics.drawable.GradientDrawable shape = new android.graphics.drawable.GradientDrawable();
        shape.setColor(selected ? 0xff5b386f : 0xffecddf6);
        shape.setCornerRadius(consentDp(22));
        button.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22000000), shape, null));
    }

    boolean isPairingSetup() { return pairingSetup; }

    void finishPairingSetup() {
        requireMainThread();
        pairingSetup = false;
        if (foreground && pendingOffer != null) showPendingOffer(generation);
    }

    private void allowConnection(long requestGeneration, boolean grantSession) {
        allowConnection(requestGeneration, grantSession, false);
    }

    private void allowConnection(long requestGeneration, boolean grantSession, boolean persistent) {
        dialog = null;
        if (!active(requestGeneration)) { stop(); return; }
        sessionControl = !viewerMode && grantSession;
        keepOnSwitch = !viewerMode && (listener.durablePairOffered() ? sessionControl
            : context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).getBoolean("keepSessionOnSwitch", true));
        backgroundRestore = sessionControl && keepOnSwitch && listener.prepareBackgroundRestore();
        if (persistent && (!backgroundRestore || !listener.onDurableGrant())) {
            android.widget.Toast.makeText(context, "Persistent pairing requires background Jolt attention and permissions.", android.widget.Toast.LENGTH_LONG).show();
            stop();
            return;
        }
        JSONObject offer = pendingOffer;
        pendingOffer = null;
        if (pendingHost) listener.onHostApproved();
        startTransport(offer, requestGeneration);
    }

    public void stop() {
        requireMainThread();
        if (updating != null) { updating.cancel(); updating = null; }
        paused = false;
        generation++;
        transfer = null;
        connected = false;
        sessionControl = false;
        keepOnSwitch = false;
        backgroundRestore = false;
        viewerRetention = false;
        session = frame = frameUrl = null;
        stunServer = null;
        pendingOffer = null;
        pendingHost = false;
        pendingAskEachTime = null;
        pairingSetup = false;
        expires = 0;
        requestIds.clear();
        if (dialog != null) { AlertDialog previous = dialog; dialog = null; previous.dismiss(); }
        if (transport != null) {
            WebView previous = transport;
            transport = null;
            if (previous.getParent() instanceof ViewGroup) ((ViewGroup) previous.getParent()).removeView(previous);
            previous.destroy();
        }
        listener.onState("stopped");
    }

    boolean resumePairedHost(String roomId, long expiresAt, String stunUrl) {
        return resumeHost(roomId, expiresAt, stunUrl, true);
    }

    boolean resumeHost(String roomId, long expiresAt, String stunUrl, boolean paired) {
        requireMainThread();
        if (viewerMode || pendingOffer != null || transport != null || dialog != null
            || !validStun(stunUrl) || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
            || roomId == null || !roomId.matches("[A-Za-z0-9_-]{22}")
            || !BrokerDeadline.plausible(expiresAt, System.currentTimeMillis(), 605000)) return false;
        session = roomId;
        stunServer = stunUrl;
        expires = expiresAt;
        pendingHost = sessionControl = keepOnSwitch = true;
        backgroundRestore = paired;
        paused = !foreground;
        long requestGeneration = ++generation;
        listener.onHostApproved();
        startTransport(new JSONObject(), requestGeneration);
        handler.postDelayed(() -> { if (generation == requestGeneration && !connected) stop(); },
            Math.min(600000 + BrokerDeadline.SKEW_GRACE_MS, BrokerDeadline.remaining(expires)));
        return transport != null;
    }

    private boolean mayNegotiate(long expectedGeneration) {
        // Negotiating a retained channel never authorizes operations on the hidden page.
        return active(expectedGeneration) || (!viewerMode && (paused || (sessionControl && backgroundRestore))
            && sessionActive(expectedGeneration));
    }

    private void startTransport(JSONObject offer, long requestGeneration) {
        if (!mayNegotiate(requestGeneration)) return;
        WebViewAssetLoader assets = new WebViewAssetLoader.Builder().setDomain("tether-peer.invalid")
            .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(context)).build();
        transport = new WebView(context);
        WebView peer = transport;
        peer.getSettings().setJavaScriptEnabled(true);
        peer.getSettings().setAllowFileAccess(false);
        peer.getSettings().setAllowContentAccess(false);
        peer.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        peer.setAlpha(0f);
        peer.setClickable(false);
        peer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        WebViewCompat.addWebMessageListener(peer, "agentNative", Collections.singleton(ORIGIN), (view, message, origin, mainFrame, reply) -> {
            if (!mainFrame || !ORIGIN.equals(origin.toString()) || transport != view || !sessionActive(requestGeneration)) return;
            handlePeerMessage(message.getData(), requestGeneration);
        });
        peer.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if ("https".equals(uri.getScheme()) && "tether-peer.invalid".equals(uri.getHost()) && uri.getPath() != null && uri.getPath().startsWith("/assets/agent-peer/")) {
                    WebResourceResponse response = assets.shouldInterceptRequest(uri);
                    if (response != null) return response;
                }
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (transport == view && PAGE.equals(url) && mayNegotiate(requestGeneration)) {
                    String stunArgument = stunServer == null ? "null" : JSONObject.quote(stunServer);
                    if (pendingHost) view.evaluateJavascript("window.tetherAgent.create(" + JSONObject.quote(session) + "," + expires + "," + stunArgument + "," + JSONObject.quote(viewerMode ? "tether-viewer" : "tether-proof") + ")", null);
                    else view.evaluateJavascript("window.tetherAgent.accept(" + offer.toString() + "," + stunArgument + ")", null);
                }
            }
        });
        if (activity != null && foreground) activity.addContentView(peer, new FrameLayout.LayoutParams(1, 1));
        peer.loadUrl(PAGE);
    }

    private void handlePeerMessage(String raw, long requestGeneration) {
        try {
            if (raw == null || raw.length() > 110000) return;
            JSONObject message = new JSONObject(raw);
            switch (message.optString("type")) {
                case "offer":
                    if (!pendingHost || message.optInt("version") != 1 || !session.equals(message.optString("session")) || message.optLong("expires") != expires || !message.optString("sdp").startsWith("v=0")) { stop(); return; }
                    listener.onOffer(message.toString());
                    break;
                case "answer":
                    if (message.optInt("version") != 1 || !session.equals(message.optString("session")) || message.optLong("expires") != expires || !message.optString("sdp").startsWith("v=0")) { stop(); return; }
                    message.put("type", "answer");
                    listener.onAnswer(message.toString());
                    break;
                case "path":
                    if (!connected) break;
                    // Only the local WebRTC stats bridge can update the path.
                case "open":
                    if (!session.equals(message.optString("session"))) { stop(); return; }
                    String path = message.optString("path");
                    if (!"direct".equals(path) && !"relay".equals(path)) path = "unknown";
                    connected = true;
                    listener.onState("connected:" + path + (sessionControl ? ":session" : ""));
                    break;
                case "request":
                    if (connected) {
                        String packet = message.optString("data");
                        if (viewerMode) {
                            if (sessionActive(requestGeneration) && (active(requestGeneration) || retainsBackground()) && packet.length() <= 4096) listener.onViewerMessage(packet);
                        } else requestOperation(packet, requestGeneration);
                    }
                    break;
                case "ended":
                    String reason = message.optString("reason");
                    if ("expired".equals(reason)) endWithNotice("Invitation expired.");
                    else if ("failed".equals(reason)) endWithNotice("Peer connection lost.");
                    else if ("closed".equals(reason)) endWithNotice("Connection channel closed.");
                    else stop();
                    break;
                default:
                    break;
            }
        } catch (Exception invalid) { stop(); }
    }

    private SurfaceTransfer transfer;
    private void requestOperation(String raw, long requestGeneration) {
        try {
            JSONObject request = new JSONObject(raw);
            String id = request.getString("id");
            String type = request.getString("type");
            if ("render_part".equals(type)) {
                if (!connected || viewerMode || !active(requestGeneration) || !id.matches("[A-Za-z0-9._-]{1,80}")) {
                    transfer = null; return;
                }
                if (request.optInt("offset", -1) == 0) transfer = new SurfaceTransfer(id, uiEpoch);
                if (transfer == null || !transfer.add(request, uiEpoch)) { transfer = null; sendResult(id,false,null); return; }
                if (!request.optBoolean("last")) return;
                String source = transfer.buffer.toString();
                transfer = null;
                if (source.getBytes(StandardCharsets.UTF_8).length > 4194304) { sendResult(id,false,null); return; }
                requestOperation(new JSONObject().put("id", id).put("type", "render").put("source",source).toString(), requestGeneration);
                return;
            }
            if ("update-ready".equals(type)) {
                if (connected && sessionControl && updating != null) updating.acknowledge(id, request.optString("room"));
                return;
            }
            if (!id.matches("[A-Za-z0-9._-]{1,80}") || !requestIds.add(id)) return;
            if (requestIds.size() > 1024) requestIds.remove(requestIds.iterator().next());
            if (dialog != null || SystemClock.elapsedRealtime() - lastRequestAt < 750) { sendResult(id, false, null); return; }
            lastRequestAt = SystemClock.elapsedRealtime();
            if ("request_update".equals(type) || "update_status".equals(type)) {
                // Only a current session grant and the separate owner update opt-in authorize
                // this native operation. Background access still requires the existing hold.
                if (!sessionControl || !sessionActive(requestGeneration) || (!active(requestGeneration) && !retainsBackground())) {
                    sendResult(id, false, null);
                    return;
                }
                if ("update_status".equals(type)) {
                    sendResult(id, true, AgentSelfUpdate.status(context));
                } else {
                    UpdateContinuation handoff = keepOnSwitch && request.optBoolean("resumeUpdate")
                        ? new UpdateContinuation(context, id, this::sendUpdatePacket) : null;
                    boolean scheduled = TetherUpdates.requestAgentUpdate(context, () ->
                        connected && sessionControl && sessionActive(requestGeneration)
                            && (active(requestGeneration) || retainsBackground()), handoff);
                    if (scheduled) updating = handoff;
                    sendResult(id, scheduled, AgentSelfUpdate.status(context));
                }
                return;
            }
            if (!active(requestGeneration)) {
                boolean attention = "show_jolt".equals(type) || "jolt_react".equals(type)
                    || "jolt_sound".equals(type) || ("jolt_message".equals(type) && validText(request.optString("text")));
                if (retainsBackground() && attention) {
                    listener.backgroundAttention(type, request.optString("text"), ok -> {
                        if (sessionActive(requestGeneration) && connected) sendResult(id, ok, null);
                    });
                } else sendResult(id, false, null);
                return;
            }
            long requestUiEpoch = uiEpoch;
            if ("render".equals(type) || "present_openui".equals(type) || "present_decision".equals(type) || "view_canvas".equals(type) || "jolt_message".equals(type)
                    || "jolt_react".equals(type) || "jolt_sound".equals(type) || "show_jolt".equals(type) || "jolt_status".equals(type) || "close_openui".equals(type) || "show_home".equals(type)) {
                String source = "present_decision".equals(type) ? decisionSource(request) : request.optString("source");
                String message = request.optString("text");
                if ("present_decision".equals(type) && source == null) { sendResult(id, false, null); return; }
                if ("present_openui".equals(type) && (source.isEmpty() || source.getBytes(StandardCharsets.UTF_8).length > 16384)) { sendResult(id, false, null); return; }
                if ("jolt_message".equals(type) && !validText(message)) { sendResult(id, false, null); return; }
                JSONObject surface = "render".equals(type) ? new JSONObject(source) : null;
                boolean app = surface != null && "app".equals(surface.optString("format"));
                String description;
                switch (type) {
                    case "render": description = app ? "Save and run “" + LocalSurface.title(surface) + "”? This app runs its own scripts and stores data on this device. Only accept apps you trust." : "Show agent content in Tether?"; break;
                    case "present_openui": description = "Allow the agent to present a UI in Tether?"; break;
                    case "present_decision": description = "Allow the agent to present a decision card in Tether?"; break;
                    case "view_canvas": description = "Share the visible Tether app canvas?"; break;
                    case "jolt_message": description = "Allow Jolt to show this agent message?\n\n" + message; break;
                    case "jolt_react": description = "Allow the agent to make Jolt react?"; break;
                    case "jolt_sound": description = "Allow Jolt to play an attention sound?"; break;
                    case "show_jolt": description = "Allow the agent to restore floating Jolt?"; break;
                    case "jolt_status": description = "Share the current Jolt status?"; break;
                    case "close_openui": description = "Allow the agent to close presented content?"; break;
                    default: description = "Allow the agent to open Tether home?";
                }
                Runnable operation = () -> {
                    if (!uiActive(requestGeneration, requestUiEpoch) || !connected || ("view_canvas".equals(type) && !activity.hasWindowFocus())) { sendResult(id, false, null); return; }
                    try {
                        if ("view_canvas".equals(type)) captureCanvas(id, requestGeneration, requestUiEpoch);
                        else if (surface != null) sendResult(id, listener.onSurface(surface), null);
                        else if ("present_openui".equals(type)) sendResult(id, listener.onOpenUi(source), null);
                        else if ("present_decision".equals(type)) sendResult(id, listener.onDecision(source, request.optJSONArray("options")), null);
                        else if ("jolt_status".equals(type)) sendResult(id, true, listener.onCanvasState());
                        else sendResult(id, listener.onCanvasAction(type, message), null);
                    } catch (RuntimeException failure) { sendResult(id, false, null); }
                };
                approveOperation(id, description, sessionControl && !app, operation);
                return;
            }
            if (!listener.browserVisible() || !browser.isShown() || browser.getWidth() <= 0 || browser.getHeight() <= 0) { sendResult(id, false, null); return; }
            String currentUrl = browser.getUrl();
            if (currentUrl == null || (!"view".equals(type) && !"tap".equals(type) && !"scroll".equals(type) && !"navigate".equals(type) && !"type_text".equals(type) && !"key".equals(type))) { sendResult(id, false, null); return; }
            double x = request.optDouble("x", Double.NaN), y = request.optDouble("y", Double.NaN);
            String direction = request.optString("direction"), target = request.optString("url"), key = request.optString("key");
            String text = request.opt("text") instanceof String ? request.optString("text") : "";
            if (("tap".equals(type) || "scroll".equals(type) || "type_text".equals(type) || "key".equals(type)) && (frame == null || !frame.equals(request.optString("frame")) || !currentUrl.equals(frameUrl) || browser.getWidth() != frameWidth || browser.getHeight() != frameHeight)) { sendResult(id, false, null); return; }
            if ("tap".equals(type) && (!Double.isFinite(x) || !Double.isFinite(y) || x < 0 || x >= 1 || y < 0 || y >= 1)) { sendResult(id, false, null); return; }
            if ("scroll".equals(type) && !"up".equals(direction) && !"down".equals(direction)) { sendResult(id, false, null); return; }
            if ("navigate".equals(type) && !validNavigation(target)) { sendResult(id, false, null); return; }
            if ("type_text".equals(type) && !validText(text)) { sendResult(id, false, null); return; }
            if ("key".equals(type) && !"Enter".equals(key) && !"Backspace".equals(key)) { sendResult(id, false, null); return; }
            String expectedFrame = frame;
            String description;
            if ("view".equals(type)) description = "Share a screenshot of the visible browser with this agent?";
            else if ("tap".equals(type)) description = "Allow the agent to tap the visible browser at " + Math.round(x * 100) + "% across, " + Math.round(y * 100) + "% down?";
            else if ("scroll".equals(type)) description = "Allow the agent to scroll " + direction + " on this page?";
            else if ("type_text".equals(type)) description = "Allow the agent to enter this text in the selected field?\n\n" + text;
            else if ("key".equals(type)) description = "Allow the agent to press " + key + " in the selected field?" + ("Enter".equals(key) ? " This may submit a form." : "");
            else description = "Allow the agent to open this address?\n\n" + target;
            Runnable operation = () -> {
                if (!uiActive(requestGeneration, requestUiEpoch) || !connected || !listener.browserVisible() || !browser.isShown() || !browser.hasWindowFocus() || !currentUrl.equals(browser.getUrl())) { sendResult(id, false, null); return; }
                if ("view".equals(type)) capture(id, currentUrl);
                else if ("tap".equals(type)) tap(id, x, y);
                else if ("scroll".equals(type)) scroll(id, direction);
                else if ("type_text".equals(type) || "key".equals(type)) editText(id, type, text, key, expectedFrame, currentUrl, requestGeneration, requestUiEpoch);
                else {
                    frame = null;
                    browser.loadUrl(target);
                    listener.onAgentContent("Your agent is opening a page.");
                    sendResult(id, true, null);
                }
            };
            boolean routine = sessionControl && !("key".equals(type) && "Enter".equals(key));
            if (sessionControl && "tap".equals(type)) {
                classifyTap(x, y, ordinary -> {
                    if (!uiActive(requestGeneration, requestUiEpoch) || !connected || !expectedFrame.equals(frame) || !currentUrl.equals(browser.getUrl())) { sendResult(id, false, null); return; }
                    approveOperation(id, description, ordinary, operation);
                });
            } else approveOperation(id, description, routine, operation);
        } catch (Exception invalid) { }
    }

    private static String decisionSource(JSONObject request) {
        String title = request.optString("title");
        org.json.JSONArray options = request.optJSONArray("options");
        if (!validText(title) || options == null || options.length() < 2 || options.length() > 4) return null;
        StringBuilder children = new StringBuilder();
        StringBuilder definitions = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < options.length(); i++) {
            Object value = options.opt(i);
            if (!(value instanceof String) || !validText((String) value) || !seen.add((String) value)) return null;
            if (i > 0) children.append(',');
            String label = JSONObject.quote((String) value);
            children.append("option").append(i);
            definitions.append("\noption").append(i).append(" = Button(").append(label).append(", @ToAssistant(").append(label).append("))");
        }
        return "root = Card([heading, choices])\nheading = TextContent(" + JSONObject.quote(title) + ")\nchoices = Buttons([" + children + "])" + definitions;
    }

    private void classifyTap(double x, double y, java.util.function.Consumer<Boolean> result) {
        // Numeric coordinates have already been bounded. Inspect the visible top-level element only.
        String script = "(()=>{const e=document.elementFromPoint(" + x + "*innerWidth," + y + "*innerHeight);if(!e||e.closest('iframe,object,embed'))return false;"
            + "const a=e.closest('a,button,input,select,textarea,[role=button],[role=link]')||e;"
            + "if(a.matches('input[type=file],input[type=submit],input[type=image],button[type=submit],a[download]')||(a.tagName==='BUTTON'&&a.form&&a.type==='submit'))return false;"
            + "const label=[a.innerText,a.value,a.getAttribute('aria-label'),a.getAttribute('title'),a.getAttribute('href')].join(' ').slice(0,512);"
            + "return !/\\b(pay|purchase|buy|checkout|order|transfer|send|submit|delete|remove|confirm|authorize|approve|sign|publish|install|download|unsubscribe|cancel subscription|place order)\\b/i.test(label);})()";
        browser.evaluateJavascript(script, answer -> result.accept("true".equals(answer)));
    }

    private void approveOperation(String id, String description, boolean preapproved, Runnable operation) {
        if (preapproved) { operation.run(); return; }
        dialog = new AlertDialog.Builder(activity).setTitle("Agent request").setMessage(description)
            .setNegativeButton("Deny", (ignored, which) -> { dialog = null; sendResult(id, false, null); })
            .setPositiveButton(description.startsWith("Save and run") ? "Save and open" : "Allow once", (ignored, which) -> { dialog = null; handler.postDelayed(operation, 200); })
            .setOnCancelListener(ignored -> { dialog = null; sendResult(id, false, null); }).create();
        dialog.show();
    }

    private void captureCanvas(String id, long requestGeneration, long requestUiEpoch) {
        View canvas = listener.canvas();
        if (canvas == null || !canvas.isShown() || canvas.getWidth() <= 0 || canvas.getHeight() <= 0) { sendResult(id, false, null); return; }
        int[] position = new int[2]; canvas.getLocationInWindow(position);
        android.graphics.Rect region = new android.graphics.Rect(position[0], position[1], position[0] + canvas.getWidth(), position[1] + canvas.getHeight());
        float scale = Math.min(1f, 700f / Math.max(canvas.getWidth(), canvas.getHeight()));
        Bitmap bitmap = Bitmap.createBitmap(Math.max(1, Math.round(canvas.getWidth() * scale)), Math.max(1, Math.round(canvas.getHeight() * scale)), Bitmap.Config.ARGB_8888);
        try {
            android.view.PixelCopy.request(activity.getWindow(), region, bitmap, result -> {
                try {
                    if (result != android.view.PixelCopy.SUCCESS || !uiActive(requestGeneration, requestUiEpoch) || !connected || !activity.hasWindowFocus()) { sendResult(id, false, null); return; }
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 42, bytes);
                    if (bytes.size() > 40000) { sendResult(id, false, null); return; }
                    sendResult(id, true, new JSONObject().put("image", "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)));
                } catch (Exception failure) { sendResult(id, false, null); }
                finally { bitmap.recycle(); }
            }, handler);
        } catch (RuntimeException failure) { bitmap.recycle(); sendResult(id, false, null); }
    }

    private void capture(String id, String url) {
        Bitmap bitmap = null;
        try {
            int width = browser.getWidth(), height = browser.getHeight();
            float scale = Math.min(1f, 600f / Math.max(width, height));
            bitmap = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.scale(scale, scale);
            browser.draw(canvas);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 45, bytes);
            if (bytes.size() > 40000) { sendResult(id, false, null); return; }
            frame = UUID.randomUUID().toString(); frameUrl = url; frameWidth = width; frameHeight = height;
            JSONObject result = new JSONObject().put("frame", frame).put("image", "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
            sendResult(id, true, result);
        } catch (Exception failure) { sendResult(id, false, null); }
        finally { if (bitmap != null) bitmap.recycle(); }
    }

    private void tap(String id, double x, double y) {
        if (frame == null || !browser.getUrl().equals(frameUrl) || browser.getWidth() != frameWidth || browser.getHeight() != frameHeight) { sendResult(id, false, null); return; }
        frame = null;
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, (float) (x * browser.getWidth()), (float) (y * browser.getHeight()), 0);
        MotionEvent up = MotionEvent.obtain(now, now + 1, MotionEvent.ACTION_UP, (float) (x * browser.getWidth()), (float) (y * browser.getHeight()), 0);
        boolean accepted = browser.dispatchTouchEvent(down);
        browser.dispatchTouchEvent(up);
        down.recycle(); up.recycle();
        sendResult(id, accepted, null);
    }

    private void scroll(String id, String direction) {
        if (frame == null || !browser.getUrl().equals(frameUrl) || browser.getWidth() != frameWidth || browser.getHeight() != frameHeight) { sendResult(id, false, null); return; }
        frame = null;
        int distance = Math.max(1, Math.round(browser.getHeight() * 0.7f));
        browser.scrollBy(0, "down".equals(direction) ? distance : -distance);
        sendResult(id, true, null);
    }

    private void editText(String id, String type, String text, String key, String expectedFrame, String url, long requestGeneration, long requestUiEpoch) {
        browser.evaluateJavascript("(()=>{const e=document.activeElement;if(!e||e.disabled||e.readOnly)return false;const tag=e.tagName;const ordinary=tag==='TEXTAREA'||(tag==='INPUT'&&(e.type==='text'||e.type==='search'))||e.isContentEditable;const sensitive=/password|one-time-code|cc-|otp|pin|secret|token|card|cvc|cvv/i.test([e.autocomplete,e.name,e.id,e.getAttribute('aria-label')].join(' '));return ordinary&&!sensitive;})()", answer -> {
            if (!"true".equals(answer) || !uiActive(requestGeneration, requestUiEpoch) || !connected || !listener.browserVisible() || !browser.isShown() || !browser.hasWindowFocus() || !browser.hasFocus() || !url.equals(browser.getUrl()) || expectedFrame == null || !expectedFrame.equals(frame) || browser.getWidth() != frameWidth || browser.getHeight() != frameHeight) { sendResult(id, false, null); return; }
            android.view.inputmethod.EditorInfo info = new android.view.inputmethod.EditorInfo();
            android.view.inputmethod.InputConnection input = browser.onCreateInputConnection(info);
            int kind = info.inputType & android.text.InputType.TYPE_MASK_CLASS;
            int variation = info.inputType & android.text.InputType.TYPE_MASK_VARIATION;
            if (input == null || kind != android.text.InputType.TYPE_CLASS_TEXT || (variation != android.text.InputType.TYPE_TEXT_VARIATION_NORMAL && variation != android.text.InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT)) { sendResult(id, false, null); return; }
            frame = null;
            try {
                boolean dispatched;
                if ("type_text".equals(type)) dispatched = input.commitText(text, 1);
                else if ("Backspace".equals(key)) dispatched = input.deleteSurroundingTextInCodePoints(1, 0);
                else {
                    long time = SystemClock.uptimeMillis();
                    boolean down = input.sendKeyEvent(new android.view.KeyEvent(time, time, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER, 0));
                    boolean up = input.sendKeyEvent(new android.view.KeyEvent(time, time, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER, 0));
                    dispatched = down || up;
                }
                if (dispatched && "type_text".equals(type)) listener.onAgentContent("Your agent entered text.");
                sendResult(id, dispatched, null);
            }
            catch (RuntimeException failure) { sendResult(id, false, null); }
        });
    }

    private static boolean validText(String value) {
        if (value == null || value.isEmpty() || value.length() > 200) return false;
        for (int offset = 0; offset < value.length();) {
            int character = value.codePointAt(offset);
            if (Character.isISOControl(character) || character >= 0xd800 && character <= 0xdfff || character >= 0x202a && character <= 0x202e || character >= 0x2066 && character <= 0x2069) return false;
            offset += Character.charCount(character);
        }
        return true;
    }

    private static boolean validNavigation(String value) {
        if (value == null || value.length() > 2048) return false;
        try {
            java.net.URI uri = new java.net.URI(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                && uri.getPort() != 0 && uri.getPort() <= 65535;
        } catch (java.net.URISyntaxException invalid) { return false; }
    }

    private void sendResult(String id, boolean allowed, JSONObject data) {
        if (transport == null || !connected || !listener.authorizationActive()) return;
        try {
            JSONObject result = new JSONObject().put("type", "result").put("id", id).put("allowed", allowed);
            if (data != null) result.put("data", data);
            transport.evaluateJavascript("window.tetherAgent.send(" + JSONObject.quote(result.toString()) + ")", null);
        } catch (Exception ignored) { }
    }

    boolean sendViewerPacket(String packet) {
        requireMainThread();
        if (!viewerMode || transport == null || !connected || packet == null || packet.length() > 60000) return false;
        if (!foreground) {
            // A retained peer may receive a paused roster, never an offscreen frame.
            if (!retainsBackground()) return false;
            try { JSONObject state = new JSONObject(packet); if (!"viewer_state".equals(state.optString("type")) || !state.optBoolean("paused")) return false; }
            catch (Exception invalid) { return false; }
        }
        transport.evaluateJavascript("window.tetherAgent.sendViewer(" + JSONObject.quote(packet) + ")", null);
        return true;
    }

    boolean sendViewerChoice(String participantId, String name, String option) {
        requireMainThread();
        if (viewerMode || transport == null || !foreground || !connected || !listener.authorizationActive() || participantId == null || !participantId.matches("[A-Za-z0-9_-]{22}") || !validText(name) || name.length() > 48 || !validText(option)) return false;
        try {
            JSONObject message = new JSONObject().put("type","viewer_choice").put("source","guest").put("nameSelfReported",true).put("participantId",participantId).put("name",name).put("option",option);
            transport.evaluateJavascript("window.tetherAgent.send(" + JSONObject.quote(message.toString()) + ")",null);
            return true;
        } catch (Exception ignored) { return false; }
    }

    private void sendUpdatePacket(JSONObject packet) {
        if (!sessionControl || !connected || transport == null || !listener.authorizationActive()) return;
        transport.evaluateJavascript("window.tetherAgent.send(" + JSONObject.quote(packet.toString()) + ")", null);
    }

    public boolean sendSuggestion(String suggestion) {
        requireMainThread();
        if (viewerMode || transport == null || !foreground || !connected || !listener.authorizationActive() || suggestion == null || suggestion.getBytes(StandardCharsets.UTF_8).length > 4096) return false;
        try {
            JSONObject message = new JSONObject().put("type", "suggestion").put("text", suggestion);
            transport.evaluateJavascript("window.tetherAgent.send(" + JSONObject.quote(message.toString()) + ")", null);
            return true;
        } catch (Exception ignored) { return false; }
    }

    private boolean active(long expectedGeneration) {
        return foreground && activity != null && browser != null && !activity.isFinishing() && !activity.isDestroyed() && sessionActive(expectedGeneration);
    }

    private boolean sessionActive(long expectedGeneration) {
        return generation == expectedGeneration && listener.authorizationActive() && (connected || BrokerDeadline.live(expires));
    }

    private boolean uiActive(long expectedGeneration, long expectedUiEpoch) {
        return uiEpoch == expectedUiEpoch && active(expectedGeneration);
    }

    static boolean validStun(String value) {
        if (value == null) return true;
        if (!value.matches("stun:[A-Za-z0-9.-]+(?::[0-9]{1,5})?")) return false;
        int colon = value.lastIndexOf(':');
        if (colon > 4) {
            try { int port = Integer.parseInt(value.substring(colon + 1)); return port > 0 && port <= 65535; }
            catch (NumberFormatException invalid) { return false; }
        }
        return true;
    }

    private static void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Use AgentPeer on the main thread");
    }
}
