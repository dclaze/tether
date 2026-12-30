package chat.dclaze.tether.browser;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Toast;
import android.widget.TextView;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import java.util.Collections;
import java.util.UUID;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private WebView web;
    private EditText address;
    private LinearLayout browserToolbar;
    private Button browserBack;
    private TextView cardTitle;
    private ProgressBar progress;
    private boolean awaitingOverlayPermission;
    private boolean awaitingAppInfo;
    private JoltView joltButton;
    private JoltView homeJolt;
    private LinearLayout hero;
    private JoltSound joltSound;
    private Button connectAgent;
    private LinearLayout workspace, savedApps, homeContent;
    private int shelfGeneration;
    private EditText taskInput;
    private TextView lastRequest;
    private TextView connectionNotice;
    private TextView invitationExpiry;
    private Button cancelInvitation;
    private android.widget.ScrollView homeScroll;
    private AlertDialog agentMenu;
    private String connectionNoticeText;
    private ValueAnimator connectionWidthAnimation;
    private Button homeMenu;
    private TextView homeTitle;
    private TextView buildLabel;
    private TextView homeWelcome;
    private boolean assistantConnectedOnce;
    private boolean homeMode = true;
    private ShareAction shareButton;
    private TextView agentMessage;
    private String authoredAgentMessage;
    private boolean agentActivityShown;
    private LinearLayout agentMessageRow;
    private LinearLayout agentReplyActions;
    private AgentRendezvous agent;
    private AgentRendezvous.Listener agentListener;
    private String agentState = "stopped";
    private HarnessProfile harnessProfile;
    private HarnessConnectionView harnessConnection;
    private long agentSessionEpoch;
    private boolean pairingOverlayRequested;
    private boolean pairingNotificationSettingsRequested;
    private boolean foreground;
    private boolean joltActive;
    private final BroadcastReceiver joltState = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (JoltService.STATE_CHANGED.equals(intent.getAction())) setJoltActive(intent.getBooleanExtra("active", false));
        }
    };
    private SharedBrowsing sharing;
    private DirectViewerHost directViewer;
    private FrameLayout browserSurface;
    private LinearLayout interactiveSurface;
    private TetherOpenUI interactiveRenderer;
    private LocalSurface localSurface;
    private java.util.Set<String> currentDecisionOptions;
    private long currentDecisionEpoch;
    private static final String INVITATION_HINT = "Paste in a trusted chat. Approve here.";
    private static final String RADIO_ORIGIN = "https://radio-club-study-2026.dclaze.chatgpt.site";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        assistantConnectedOnce = getPreferences(MODE_PRIVATE).getBoolean("assistantConnectedOnce", false);
        joltSound = new JoltSound(this);
        if (state != null) {
            awaitingOverlayPermission = state.getBoolean("awaitingOverlayPermission");
            awaitingAppInfo = state.getBoolean("awaitingAppInfo");
            pairingOverlayRequested = state.getBoolean("pairingOverlayRequested");
            pairingNotificationSettingsRequested = state.getBoolean("pairingNotificationSettingsRequested");
        }
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        getWindow().setStatusBarColor(Color.rgb(66, 39, 83));
        getWindow().setNavigationBarColor(Color.rgb(66, 39, 83));
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(239, 224, 247));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        LinearLayout toolbar = new LinearLayout(this);
        browserToolbar = toolbar;
        toolbar.setPadding(dp(10), dp(8), dp(10), dp(8));
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackgroundColor(Color.rgb(91, 56, 111));
        Button back = new Button(this);
        browserBack = back;
        back.setText("‹"); back.setTextSize(25); back.setTextColor(Color.WHITE); back.setAllCaps(false); back.setPadding(0,0,0,0);
        back.setBackground(rounded(Color.rgb(117, 76, 136), 14)); back.setContentDescription("Back");
        back.setOnClickListener(v -> goBack());
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        address = new EditText(this);
        address.setSingleLine(true);
        address.setTextSize(16);
        address.setTextColor(Color.rgb(60,35,72)); address.setHintTextColor(Color.rgb(120,91,132));
        address.setBackground(rounded(Color.rgb(249, 241, 252), 16)); address.setPadding(dp(13), 0, dp(10), 0);
        address.setHint("Search or type a URL");
        address.setSelectAllOnFocus(true);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        address.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_GO || event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_UP) { navigate(); return true; }
            return false;
        });
        LinearLayout.LayoutParams addressLayout = new LinearLayout.LayoutParams(0, dp(54), 1); addressLayout.setMargins(dp(8),0,dp(7),0);
        toolbar.addView(address, addressLayout);
        cardTitle = new TextView(this);
        cardTitle.setTextSize(16);
        cardTitle.setTextColor(Color.WHITE);
        cardTitle.setSingleLine(true);
        cardTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        cardTitle.setGravity(Gravity.CENTER);
        cardTitle.setVisibility(View.GONE);
        toolbar.addView(cardTitle, new LinearLayout.LayoutParams(0, dp(48), 1));
        joltButton = new JoltView(this);
        joltButton.setContentDescription("Jolt menu");
        joltButton.setOnClickListener(v -> {
            android.widget.PopupMenu menu = new android.widget.PopupMenu(this, joltButton);
            menu.getMenu().add(agentState.startsWith("connected:") ? "Connected · Manage" : "Assistant")
                .setOnMenuItemClickListener(item -> { showAgentMenu(); return true; });
            menu.getMenu().add("Share").setOnMenuItemClickListener(item -> { shareButton.performClick(); return true; });
            menu.getMenu().add("Jolt settings").setOnMenuItemClickListener(item -> { showJoltSettings(); return true; });
            menu.getMenu().add("Home").setOnMenuItemClickListener(item -> { closeInteractiveContent(); showHome(); return true; });
            menu.show();
        });
        toolbar.addView(joltButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        root.addView(toolbar);
        agentMessageRow = new LinearLayout(this);
        agentMessageRow.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bubble = rounded(Color.rgb(255, 251, 255), 20);
        bubble.setCornerRadii(new float[]{dp(20),dp(20),dp(4),dp(4),dp(20),dp(20),dp(20),dp(20)});
        agentMessageRow.setBackground(bubble);
        agentMessageRow.setElevation(dp(2));
        agentMessageRow.setVisibility(View.GONE);
        agentMessage = new TextView(this);
        agentMessage.setTextColor(Color.rgb(66, 39, 83));
        agentMessage.setTextSize(15);
        agentMessage.setLineSpacing(dp(2), 1f);
        agentMessage.setPadding(dp(14), dp(6), dp(14), dp(6));
        agentMessage.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        agentMessageRow.addView(agentMessage);
        agentReplyActions = new LinearLayout(this);
        agentReplyActions.setGravity(Gravity.END);
        agentReplyActions.setVisibility(View.GONE);
        Button replyToJolt = new Button(this); replyToJolt.setText("Reply"); replyToJolt.setAllCaps(false);
        replyToJolt.setOnClickListener(v -> replyToJolt()); styleSignalButton(replyToJolt); agentReplyActions.addView(replyToJolt);
        Button dismissMessage = new Button(this); dismissMessage.setText("Dismiss message"); dismissMessage.setAllCaps(false);
        dismissMessage.setOnClickListener(v -> clearAgentMessage()); styleSignalButton(dismissMessage); agentReplyActions.addView(dismissMessage);
        agentMessageRow.addView(agentReplyActions);
        LinearLayout.LayoutParams bubbleLayout = new LinearLayout.LayoutParams(-1, -2);
        bubbleLayout.setMargins(dp(16), dp(8), dp(16), dp(8));
        root.addView(agentMessageRow, bubbleLayout);
        LinearLayout sharingBar = new LinearLayout(this);
        sharingBar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        sharingBar.setPadding(dp(8), 0, dp(8), 0);
        sharingBar.setBackgroundColor(Color.rgb(239, 224, 247));
        LinearLayout viewers = new LinearLayout(this);
        viewers.setGravity(Gravity.CENTER_VERTICAL);
        viewers.setVisibility(View.GONE);
        sharingBar.addView(viewers);
        shareButton = new ShareAction(this);
        shareButton.setAllCaps(false);
        shareButton.setTextColor(Color.rgb(66, 39, 83));
        shareButton.setBackground(rounded(Color.rgb(222, 197, 235), 18));
        LinearLayout.LayoutParams shareSize = new LinearLayout.LayoutParams(dp(48), dp(48));
        shareSize.setMargins(dp(8), dp(3), 0, dp(3));
        sharingBar.addView(shareButton, shareSize);
        homeMenu = new Button(this);
        homeMenu.setText("");
        homeMenu.setContentDescription("Settings");
        homeMenu.setTooltipText("Settings");
        homeMenu.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_settings, 0, 0, 0);
        homeMenu.setPadding(dp(12), 0, dp(12), 0);
        homeMenu.setMinWidth(0); homeMenu.setMinimumWidth(0);
        homeMenu.setBackground(rounded(Color.rgb(249, 241, 252), 18));
        homeMenu.setOnClickListener(view -> showHomeMenu());
        LinearLayout.LayoutParams menuSize = new LinearLayout.LayoutParams(dp(48), dp(48));
        menuSize.setMargins(dp(8), dp(3), 0, dp(3));
        sharingBar.addView(homeMenu, menuSize);
        root.addView(sharingBar);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100); progress.setProgressTintList(ColorStateList.valueOf(Color.rgb(167, 104, 190))); progress.setVisibility(View.GONE);
        root.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));
        homeScroll = new android.widget.ScrollView(this);
        homeScroll.setClipToPadding(false);
        homeContent = new LinearLayout(this);
        homeContent.setOrientation(LinearLayout.VERTICAL);
        homeScroll.addView(homeContent, new android.widget.ScrollView.LayoutParams(-1, -2));
        root.addView(homeScroll, new LinearLayout.LayoutParams(-1, -2));
        homeTitle = new TextView(this);
        homeTitle.setText("tether");
        homeTitle.setTextSize(34);
        homeTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        homeTitle.setTextColor(Color.rgb(60, 35, 72));
        homeTitle.setGravity(Gravity.CENTER);
        homeContent.addView(homeTitle, new LinearLayout.LayoutParams(-1, -2));
        homeWelcome = new TextView(this);
        homeWelcome.setText("A shared space for you and your AI.");
        homeWelcome.setTextSize(15);
        homeWelcome.setTextColor(Color.rgb(66, 39, 83));
        homeWelcome.setGravity(Gravity.CENTER);
        homeWelcome.setPadding(dp(16), 0, dp(16), dp(8));
        homeContent.addView(homeWelcome, new LinearLayout.LayoutParams(-1, -2));
        hero = new LinearLayout(this); hero.setGravity(Gravity.CENTER);
        homeJolt = new JoltView(this); homeJolt.setContentDescription("Jolt settings"); homeJolt.setOnClickListener(v -> showJoltSettings());
        hero.addView(homeJolt, new LinearLayout.LayoutParams(dp(132), dp(132)));
        harnessConnection = new HarnessConnectionView(this);
        harnessConnection.setVisibility(View.GONE);
        hero.addView(harnessConnection, new LinearLayout.LayoutParams(-1, -2));
        homeContent.addView(hero, new LinearLayout.LayoutParams(-1, dp(132)));
        connectAgent = new Button(this); connectAgent.setText("+ Add agent"); connectAgent.setTextSize(16); connectAgent.setAllCaps(false);
        connectAgent.setTextColor(Color.WHITE); connectAgent.setBackground(rounded(Color.rgb(91, 56, 111), 24));
        connectAgent.setOnClickListener(v -> showAgentMenu());
        connectAgent.setMinHeight(dp(48));
        connectAgent.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams connectLayout = new LinearLayout.LayoutParams(dp(232), -2); connectLayout.gravity = Gravity.CENTER_HORIZONTAL; connectLayout.setMargins(0, dp(4), 0, dp(4));
        workspace = new LinearLayout(this);
        workspace.setOrientation(LinearLayout.VERTICAL);
        workspace.setPadding(dp(18), dp(14), dp(18), dp(12));
        workspace.setBackground(rounded(Color.rgb(252,247,254), 24));
        workspace.setVisibility(View.GONE);
        LinearLayout.LayoutParams workspaceLayout = new LinearLayout.LayoutParams(-1,-2);
        workspaceLayout.setMargins(dp(18), dp(12), dp(18), dp(16));
        homeContent.addView(workspace, workspaceLayout);
        lastRequest = new TextView(this);
        lastRequest.setTextSize(17);
        lastRequest.setTextColor(Color.rgb(65,39,82));
        lastRequest.setVisibility(View.GONE);
        lastRequest.setMaxLines(3);
        lastRequest.setEllipsize(android.text.TextUtils.TruncateAt.END);
        workspace.addView(lastRequest);
        taskInput = new EditText(this);
        taskInput.setHint("Ask your agent…");
        taskInput.setTextSize(18);
        taskInput.setMaxLines(3);
        taskInput.setMinHeight(dp(62));
        taskInput.setBackgroundColor(Color.TRANSPARENT);
        taskInput.setTextColor(Color.rgb(60,35,72));
        taskInput.setHintTextColor(Color.rgb(112,83,128));
        taskInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(1000)});
        taskInput.setSaveEnabled(false);
        workspace.addView(taskInput);
        LinearLayout actions = new LinearLayout(this);
        workspace.addView(actions);
        Button browse = new Button(this);
        browse.setText("Browse web");
        browse.setAllCaps(false);
        browse.setBackground(rounded(Color.rgb(238,222,247), 24));
        browse.setTextColor(Color.rgb(65,39,82));
        browse.setOnClickListener(v -> openBrowser());
        actions.addView(browse, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button send = new Button(this);
        send.setText("Send");
        send.setAllCaps(false);
        send.setTextColor(Color.WHITE);
        send.setBackground(rounded(Color.rgb(91,56,111),24));
        LinearLayout.LayoutParams sendLayout = new LinearLayout.LayoutParams(0, dp(48), 1);
        sendLayout.setMarginStart(dp(10));
        actions.addView(send, sendLayout);
        send.setOnClickListener(v -> {
            String text = taskInput.getText().toString().trim();
            if (text.isEmpty()) { taskInput.requestFocus(); return; }
            if (!foreground || !agentState.startsWith("connected:") || agent == null || !agent.sendSuggestion(text)) {
                Toast.makeText(this, "Couldn’t send. Check the connection.", Toast.LENGTH_SHORT).show();
                return;
            }
            lastRequest.setText("You · " + text);
            lastRequest.setVisibility(View.VISIBLE);
            taskInput.setText("");
            ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(v.getWindowToken(), 0);
            taskInput.clearFocus();
        });
        homeContent.addView(connectAgent, connectLayout);
        savedApps = new LinearLayout(this);
        savedApps.setOrientation(LinearLayout.VERTICAL);
        savedApps.setPadding(dp(18), dp(6), dp(18), dp(16));
        homeContent.addView(savedApps, new LinearLayout.LayoutParams(-1, -2));
        refreshApps();
        connectionNotice = new TextView(this);
        connectionNotice.setTextSize(14);
        connectionNotice.setTextColor(Color.rgb(66, 39, 83));
        connectionNotice.setGravity(Gravity.CENTER);
        connectionNotice.setPadding(dp(16), 0, dp(16), 0);
        connectionNotice.setVisibility(View.GONE);
        connectionNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        homeContent.addView(connectionNotice, new LinearLayout.LayoutParams(-1, -2));
        invitationExpiry = new TextView(this);
        invitationExpiry.setTextSize(13);
        invitationExpiry.setTextColor(Color.rgb(66, 39, 83));
        invitationExpiry.setGravity(Gravity.CENTER);
        invitationExpiry.setVisibility(View.GONE);
        homeContent.addView(invitationExpiry, new LinearLayout.LayoutParams(-1, -2));
        cancelInvitation = new Button(this);
        cancelInvitation.setText("Cancel and start over");
        cancelInvitation.setAllCaps(false);
        cancelInvitation.setTextSize(14);
        cancelInvitation.setTextColor(Color.rgb(91, 56, 111));
        cancelInvitation.setBackgroundColor(Color.TRANSPARENT);
        cancelInvitation.setMinHeight(dp(48));
        cancelInvitation.setOnClickListener(view -> { if (agent != null) agent.cancelPendingInvitation(); });
        cancelInvitation.setVisibility(View.GONE);
        LinearLayout.LayoutParams cancelLayout = new LinearLayout.LayoutParams(-2, -2);
        cancelLayout.gravity = Gravity.CENTER_HORIZONTAL;
        homeContent.addView(cancelInvitation, cancelLayout);
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(239, 224, 247));
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportMultipleWindows(false);
        installSignalBridge();
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                if ("https".equalsIgnoreCase(scheme)) return false;
                Toast.makeText(MainActivity.this, "This preview opens HTTPS links only", Toast.LENGTH_SHORT).show();
                return true;
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (sharing != null) sharing.pageChanged();
                if (directViewer != null) directViewer.pageChanged();
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (sharing != null) sharing.pageChanged();
                if (directViewer != null) directViewer.pageChanged();
                homeMode = "https://tether.invalid/".equals(url);
                updateMode();
                if (url != null) address.setText(url.startsWith("https://tether.invalid/") ? "" : url);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int value) {
                progress.setProgress(value);
                progress.setVisibility(value >= 100 ? View.GONE : View.VISIBLE);
            }
        });
        browserSurface = new FrameLayout(this);
        browserSurface.addView(web, new FrameLayout.LayoutParams(-1, -1));
        SharedBrowsing.PointerOverlay pointers = new SharedBrowsing.PointerOverlay(this);
        browserSurface.addView(pointers, new FrameLayout.LayoutParams(-1, -1));
        root.addView(browserSurface, new LinearLayout.LayoutParams(-1, 0, 1));
        buildLabel = new TextView(this);
        buildLabel.setText("Preview " + BuildConfig.VERSION_CODE);
        buildLabel.setGravity(Gravity.END);
        buildLabel.setTextSize(12);
        buildLabel.setTextColor(Color.rgb(96, 70, 110));
        buildLabel.setPadding(dp(12), dp(4), dp(16), dp(8));
        root.addView(buildLabel, new LinearLayout.LayoutParams(-1, -2));
        sharing = new SharedBrowsing(this, web, shareButton, viewers, pointers);
        agentListener = new AgentRendezvous.Listener() {
            @Override public void onState(String state) {
                if (!state.equals(agentState)) {
                    dismissAgentMenu();
                    if ("failed".equals(state)) connectionNoticeText = "Connection failed. Try again.";
                    else if ("invite-expired".equals(state)) connectionNoticeText = "Invitation expired. Add agent to try again.";
                    else if ("stopped".equals(state)) {
                        if (!"failed".equals(agentState) && !"invite-expired".equals(agentState)) connectionNoticeText = agent != null && agent.endNotice() != null ? agent.endNotice() : "Connection closed.";
                    } else if ("invite-copied".equals(state)) connectionNoticeText = null;
                    else connectionNoticeText = null;
                }
                boolean newlyConnected = state.startsWith("connected:") && !agentState.startsWith("connected:");
                if (state.startsWith("connected:") && !assistantConnectedOnce) {
                    assistantConnectedOnce = true;
                    getPreferences(MODE_PRIVATE).edit().putBoolean("assistantConnectedOnce", true).apply();
                }
                agentState = state;
                updateAgentConnectionAction(newlyConnected);
                updateHarnessConnection();
                if ("stopped".equals(state) || "invite-expired".equals(state) || "failed".equals(state) || "pairing-waiting".equals(state) || "pairing-paused".equals(state) || "pairing-revoking".equals(state)) {
                    agentSessionEpoch++;
                    clearAgentMessage();
                    closeInteractiveContent();
                }
                if ("approval-pending".equals(state) && !foreground) JoltOverlayControl.showPrompt(MainActivity.this, JoltPrompt.CONNECTION_REVIEW);
                if ("failed".equals(state) && foreground) Toast.makeText(MainActivity.this, "Assistant connection failed", Toast.LENGTH_SHORT).show();
            }
            @Override public void onHarnessProfile(HarnessProfile profile) {
                harnessProfile = profile;
                joltButton.setAgentIcon(profile == null ? null : profile.avatar);
                updateHarnessConnection();
            }
            @Override public void onInviteReady() { if (foreground) showAgentMenu(); }
            @Override public void onPairingPermissions() { beginPairingPermissions(); }
            @Override public View canvas() { return root; }
            @Override public void onBackgroundMessage(String message) {
                showAgentBubble(message, true, false);
                if (interactiveSurface != null && joltActive) JoltOverlayControl.clearAgentMessage(MainActivity.this);
            }
            @Override public void onAgentContent(String activity) {
                showAgentBubble(activity, false, true);
            }
            @Override public boolean browserVisible() { return interactiveSurface == null; }
            @Override public boolean onCanvasAction(String type, String message) { return canvasAction(type, message); }
            @Override public JSONObject onCanvasState() {
                try {
                    boolean overlayPermission = Settings.canDrawOverlays(MainActivity.this);
                    boolean restoreEnabled = getPreferences(MODE_PRIVATE).getBoolean("agentRestoreJolt", false);
                    return new JSONObject().put("floating", joltActive).put("canRestore", overlayPermission && restoreEnabled)
                        .put("overlayPermission", overlayPermission).put("restoreEnabled", restoreEnabled);
                }
                catch (org.json.JSONException ignored) { return new JSONObject(); }
            }
            @Override public boolean onDecision(String source, org.json.JSONArray options) {
                long epoch = agentSessionEpoch;
                java.util.Set<String> choices = new java.util.HashSet<>();
                for (int i = 0; i < options.length(); i++) choices.add(options.optString(i));
                boolean shown = showInteractiveContent(source, suggestion -> {
                    if (epoch != agentSessionEpoch || !agent.sendSuggestion(suggestion)) Toast.makeText(MainActivity.this, "Agent is no longer connected", Toast.LENGTH_SHORT).show();
                    else closeInteractiveContent();
                }, choices);
                if (shown) onAgentContent(signalSummary(source, true));
                return shown;
            }
            @Override public boolean onSurface(JSONObject doc) { return showSurface(doc, true); }
            @Override public boolean onOpenUi(String source) {
                long epoch = agentSessionEpoch;
                boolean shown = showInteractiveContent(source, suggestion -> {
                    if (epoch != agentSessionEpoch || !agent.sendSuggestion(suggestion)) Toast.makeText(MainActivity.this, "Agent is no longer connected", Toast.LENGTH_SHORT).show();
                });
                if (shown) onAgentContent(signalSummary(source, false));
                return shown;
            }
        };
        agent = AgentRendezvous.attach(this, web, agentListener, AgentSessionService.backgroundLifecycle());
        FrameLayout appSurface = new FrameLayout(this);
        appSurface.addView(root, new FrameLayout.LayoutParams(-1, -1));
        if (!BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) {
            SharedBrowsing.PointerOverlay viewerPointers = new SharedBrowsing.PointerOverlay(this);
            appSurface.addView(viewerPointers, new FrameLayout.LayoutParams(-1, -1));
            directViewer = new DirectViewerHost(this, appSurface, web, () -> localSurface != null ? localSurface.view : interactiveRenderer != null ? (WebView) interactiveRenderer.getView() : web, () -> currentDecisionOptions, this::sendGuestChoice, shareButton, viewers, viewerPointers, sharing);
        }
        setContentView(appSurface);
        IntentFilter stateFilter = new IntentFilter(JoltService.STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(joltState, stateFilter, getPackageName() + ".INTERNAL_STATE", null, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(joltState, stateFilter, getPackageName() + ".INTERNAL_STATE", null);
        if (state == null || web.restoreState(state) == null) showHome();
        else {
            homeMode = state.getBoolean("homeMode", true);
            updateMode();
        }
        if (state == null && !Intent.ACTION_VIEW.equals(getIntent().getAction()) && !Settings.canDrawOverlays(this) && !getPreferences(MODE_PRIVATE).getBoolean("joltPromptShown", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("joltPromptShown", true).apply();
            root.post(this::requestJolt);
        }
    }

    private boolean canvasAction(String type, String message) {
        if (!foreground || isFinishing() || isDestroyed()) return false;
        switch (type) {
            case "jolt_message":
                showAgentBubble(message, true, true);
                return true;
            case "jolt_react":
                joltButton.react();
                reactVisibleHomeJolt();
                if (joltActive) JoltOverlayControl.react(this);
                return true;
            case "jolt_sound":
                boolean enabled = getPreferences(MODE_PRIVATE).getBoolean("joltSoundEnabled", true);
                boolean played = joltSound.play(JoltSound.Cue.ATTENTION, enabled);
                if (played) { joltButton.react(); reactVisibleHomeJolt(); if (joltActive) JoltOverlayControl.react(this); }
                return played;
            case "show_jolt":
                if (!Settings.canDrawOverlays(this) || !getPreferences(MODE_PRIVATE).getBoolean("agentRestoreJolt", false)) return false;
                try { if (!joltActive) startJolt(); else refreshJoltState(); return true; } catch (RuntimeException unavailable) { return false; }
            case "close_openui":
                boolean hadContent = interactiveSurface != null;
                closeInteractiveContent();
                if (hadContent) showAgentBubble("Your agent closed the card.", false, true);
                return true;
            case "show_home":
                closeInteractiveContent();
                showHome();
                showAgentBubble("Your agent opened Tether home.", false, true);
                return true;
            default: return false;
        }
    }

    private void reactVisibleHomeJolt() {
        if (!hero.isShown()) return;
        if (harnessConnection.isShown()) harnessConnection.react();
        else if (homeJolt.isShown()) homeJolt.react();
    }

    private void styleSignalButton(Button button) {
        button.setTextColor(Color.rgb(91,56,111));
        button.setBackground(rounded(Color.rgb(239,224,247), 22));
        button.setPadding(dp(16),0,dp(16),0);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-2,dp(48));
        layout.setMargins(0,0,dp(8),dp(8));
        button.setLayoutParams(layout);
    }

    private void signalIn(View view, int offset) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        view.animate().cancel();
        view.setAlpha(.35f);
        view.setTranslationY(dp(offset));
        view.animate().translationY(0).alpha(1).setDuration(260)
            .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }

    static String signalSummary(String source, boolean choice) {
        String prefix = choice ? "Choose" : "Review";
        for (String component : new String[]{"CardHeader(", "TextContent("}) {
            int start = source.indexOf(component);
            if (start < 0) continue;
            try {
                Object title = new org.json.JSONTokener(source.substring(start + component.length())).nextValue();
                if (!(title instanceof String)) continue;
                String clean = ((String)title).replaceAll("[*_~`]", "").replaceAll("[\\p{Cntrl}\\p{Cf}\\s]+", " ").trim();
                if (clean.isEmpty()) continue;
                if (clean.codePointCount(0, clean.length()) > 65)
                    clean = clean.substring(0,clean.offsetByCodePoints(0,62)).trim() + "…";
                return prefix + " · " + clean;
            } catch (org.json.JSONException ignored) { }
        }
        return choice ? "Pick an option below." : "New card to review.";
    }

    private final Runnable hideRoutineCue = () -> {
        if (!agentActivityShown || interactiveSurface != null) return;
        if (authoredAgentMessage == null) clearAgentMessage();
        else {
            agentActivityShown = false;
            agentMessage.setText("Jolt · " + authoredAgentMessage);
            agentMessage.setContentDescription(agentMessage.getText());
            agentMessageRow.setAlpha(1f);
        }
    };
    private final Runnable fadeRoutineCue = () -> {
        if (agentActivityShown && interactiveSurface == null)
            agentMessageRow.animate().alpha(0).setDuration(170).withEndAction(hideRoutineCue).start();
    };

    private void showAgentBubble(String message, boolean authored, boolean showFloating) {
        agentMessageRow.removeCallbacks(fadeRoutineCue);
        agentMessageRow.animate().cancel();
        agentMessageRow.setAlpha(1f);
        if (!authored && interactiveSurface == null) agentMessageRow.postDelayed(fadeRoutineCue, 3000);
        if (authored) authoredAgentMessage = message;
        agentActivityShown = !authored;
        String text = "Jolt · " + message;
        if (!authored && interactiveSurface == null && authoredAgentMessage != null) text += "\n" + authoredAgentMessage;
        agentMessage.setText(text);
        agentMessage.setContentDescription(text);
        agentReplyActions.setVisibility(authoredAgentMessage == null || (!authored && interactiveSurface != null) ? View.GONE : View.VISIBLE);
        boolean compact = !authored && interactiveSurface != null;
        agentMessageRow.setVisibility(compact ? View.GONE : View.VISIBLE);
        if (compact) cardTitle.setContentDescription(message);
        else signalIn(agentMessageRow, -8);
        if (ValueAnimator.areAnimatorsEnabled() && joltButton.isShown()) {
            joltButton.animate().cancel();
            joltButton.setScaleX(1.23f);
            joltButton.setScaleY(1.23f);
            joltButton.setRotation(-14f);
            joltButton.animate().scaleX(1).scaleY(1).rotation(0).setDuration(430)
                .setInterpolator(new android.view.animation.OvershootInterpolator(2f)).start();
        }
        joltButton.react();
        reactVisibleHomeJolt();
        if (showFloating && joltActive) {
            if (authored && interactiveSurface == null) JoltOverlayControl.showAgentMessage(this, message);
            else {
                // The app bubble is visible beside the controls. Keep the floating companion
                // animated without placing a second touchable bubble over the decision card.
                JoltOverlayControl.clearAgentMessage(this);
                JoltOverlayControl.react(this);
            }
        }
    }

    private void clearAgentMessage() {
        authoredAgentMessage = null;
        agentActivityShown = false;
        if (agentMessage == null) return;
        agentMessageRow.removeCallbacks(fadeRoutineCue);
        agentMessageRow.animate().cancel();
        agentMessage.setText("");
        agentMessage.setContentDescription(null);
        agentReplyActions.setVisibility(View.GONE);
        agentMessageRow.setVisibility(View.GONE);
        if (joltActive) JoltOverlayControl.clearAgentMessage(this);
    }

    private void replyToJolt() {
        long epoch = agentSessionEpoch;
        EditText reply = new EditText(this);
        reply.setHint("Your message");
        reply.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(1000)});
        new AlertDialog.Builder(this).setTitle("Reply to Jolt").setView(reply)
            .setNegativeButton("Cancel", null).setPositiveButton("Send reply", (dialog, which) -> {
                String text = reply.getText().toString().trim();
                if (!text.isEmpty() && (epoch != agentSessionEpoch || !agent.sendSuggestion(text))) Toast.makeText(this, "Agent is no longer connected", Toast.LENGTH_SHORT).show();
            }).show();
    }

    private void showHomeMenu() {
        new AlertDialog.Builder(this).setTitle("Tether")
            .setItems(new String[]{"Browse web", "Jolt settings", "Check for updates", "Agent updates", "Apps"}, (dialog, which) -> {
                if (which == 0) openBrowser();
                else if (which == 1) showJoltSettings();
                else if (which == 2) TetherUpdates.check(this);
                else if (which == 3) AgentSelfUpdate.settings(this);
                else LocalSurface.library(this);
            }).show();
    }

    private void showJoltSettings() {
        boolean soundEnabled = getPreferences(MODE_PRIVATE).getBoolean("joltSoundEnabled", true);
        boolean backgroundEnabled = getPreferences(MODE_PRIVATE).getBoolean("agentBackgroundAttention", false);
        String floatingAction = joltActive ? "Dismiss floating Jolt" : "Make Jolt float";
        new AlertDialog.Builder(this).setTitle("Jolt settings")
            .setItems(new String[]{
                floatingAction,
                soundEnabled ? "Jolt sounds on" : "Jolt sounds off",
                "Try beep",
                backgroundEnabled ? "Background Jolt attention on" : "Background Jolt attention off"
            }, (dialog, which) -> {
                if (which == 0) requestJolt();
                else if (which == 1) {
                    getPreferences(MODE_PRIVATE).edit().putBoolean("joltSoundEnabled", !soundEnabled).apply();
                    showJoltSettings();
                } else if (which == 2) {
                    reactVisibleHomeJolt();
                    if (soundEnabled && Settings.canDrawOverlays(this)) {
                        startForegroundService(new Intent(this, JoltService.class).setAction(JoltService.SIGNAL).putExtra("soundEnabled", true));
                    } else if (!joltSound.play(JoltSound.Cue.ATTENTION, soundEnabled)) {
                        Toast.makeText(this, "Sound is off, muted, or was just played", Toast.LENGTH_SHORT).show();
                    }
                    showJoltSettings();
                } else agentJoltSettings();
            }).setPositiveButton("Done", null).show();
    }

    private void agentJoltSettings() {
        boolean enabled = getPreferences(MODE_PRIVATE).getBoolean("agentBackgroundAttention", false);
        new AlertDialog.Builder(this).setTitle("Background Jolt attention")
            .setMessage("Allow a connected agent to restore Jolt, show one-line messages, react, and play attention sounds when already unmuted, even while Tether is backgrounded? Uncheck Ask each time and keep the session connected to allow this. The connection cannot access your offscreen page. Messages appear on your screen. Android overlay and notifications permissions are required. This setting is " + (enabled ? "on." : "off."))
            .setNegativeButton("Cancel", null)
            .setPositiveButton(enabled ? "Disable restore" : "Allow restore", (dialog, which) -> {
                if (!enabled && Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 490);
                } else {
                    getPreferences(MODE_PRIVATE).edit().putBoolean("agentRestoreJolt", !enabled).putBoolean("agentBackgroundAttention", !enabled).apply();
                    if (enabled && agent != null) agent.revokeBackgroundRestore();
                    else if (!enabled) Toast.makeText(this, "Background Jolt attention starts with your next approved connection.", Toast.LENGTH_LONG).show();
                }
            }).show();
    }

    private void beginPairingPermissions() {
        new AlertDialog.Builder(this).setTitle("Background Jolt attention")
            .setMessage("Allow this agent to restore Jolt, show messages, react, and play unmuted sounds while Tether is backgrounded? Page access pauses. Android overlay and notification permissions are required.")
            .setNegativeButton("Cancel", (dialog, which) -> agent.finishPairingSetup())
            .setOnCancelListener(dialog -> agent.finishPairingSetup())
            .setPositiveButton("Allow restore", (dialog, which) -> {
                if (Settings.canDrawOverlays(this)) requestPairingNotifications();
                else {
                    pairingOverlayRequested = true;
                    try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + getPackageName()))); }
                    catch (RuntimeException unavailable) { pairingOverlayRequested = false; agent.finishPairingSetup(); }
                }
            }).show();
    }

    private void requestPairingNotifications() {
        if (!Settings.canDrawOverlays(this)) { agent.finishPairingSetup(); return; }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 492);
        } else if (!AgentSessionService.notificationsVisible(this)) {
            String channel = AgentSessionService.disabledNotificationChannel(this);
            Intent settings = new Intent(channel == null ? Settings.ACTION_APP_NOTIFICATION_SETTINGS : Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            if (channel != null) settings.putExtra(Settings.EXTRA_CHANNEL_ID, channel);
            pairingNotificationSettingsRequested = true;
            try { startActivity(settings); }
            catch (RuntimeException unavailable) { pairingNotificationSettingsRequested = false; agent.finishPairingSetup(); }
        } else finishPairingPermissions(true);
    }

    private void finishPairingPermissions(boolean notifications) {
        if (notifications && Settings.canDrawOverlays(this) && AgentSessionService.notificationsVisible(this)) getPreferences(MODE_PRIVATE).edit()
            .putBoolean("agentRestoreJolt", true).putBoolean("agentBackgroundAttention", true).apply();
        if (agent != null) agent.finishPairingSetup();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == 492) finishPairingPermissions(results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        if (requestCode == 491 && directViewer != null) directViewer.notificationsResult(results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        if (requestCode == 490 && results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("agentRestoreJolt", true).putBoolean("agentBackgroundAttention", true).apply();
            Toast.makeText(this, "Background Jolt attention starts with your next approved connection.", Toast.LENGTH_LONG).show();
        }
    }

    private void showHome() {
        homeMode = true;
        updateMode();
        address.setText("");
        web.loadDataWithBaseURL("https://tether.invalid/", "<html><body style='background:#efe0f7'></body></html>", "text/html", "UTF-8", "https://tether.invalid/");
    }

    private void openBrowser() {
        homeMode = false;
        updateMode();
        address.setText("");
        web.loadDataWithBaseURL("https://tether.invalid/browser", "<html><body style='background:#efe0f7'></body></html>", "text/html", "UTF-8", "https://tether.invalid/browser");
        address.requestFocus();
    }

    private void navigate() {
        String input = address.getText().toString().trim();
        if (input.isEmpty()) return;
        String url;
        if (input.startsWith("https://")) url = input;
        else if (input.contains("://")) { Toast.makeText(this, "This preview opens HTTPS links only", Toast.LENGTH_SHORT).show(); return; }
        else if (input.contains(" ") || !input.contains(".")) url = "https://www.google.com/search?q=" + Uri.encode(input);
        else url = "https://" + input;
        closeInteractiveContent();
        ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(address.getWindowToken(), 0);
        address.clearFocus(); homeMode = false; updateMode(); web.loadUrl(url);
    }

    private void updateAgentConnectionAction(boolean newlyConnected) {
        String homeLabel;
        String toolbarLabel;
        switch (agentState) {
            case "creating-room": homeLabel = "Preparing invitation…"; toolbarLabel = "Preparing"; break;
            case "invite-ready": homeLabel = "Invitation ready"; toolbarLabel = "Invite"; break;
            case "invite-copied": homeLabel = "Waiting for agent"; toolbarLabel = "Waiting"; break;
            case "approval-pending": homeLabel = "Review connection"; toolbarLabel = "Review"; break;
            case "connecting": case "pairing-connecting": homeLabel = "Connecting assistant…"; toolbarLabel = "Connecting"; break;
            case "pairing-waiting": homeLabel = "Assistant paired · waiting"; toolbarLabel = "Paired"; break;
            case "pairing-paused": homeLabel = "Assistant pairing paused"; toolbarLabel = "Paused"; break;
            case "pairing-revoking": homeLabel = "Revocation pending"; toolbarLabel = "Revoking"; break;
            default:
                boolean connected = agentState.startsWith("connected:");
                homeLabel = connected ? "✓ Connected ›" : "+ Add agent";
                toolbarLabel = connected ? "Connected" : "Assistant";
        }
        connectAgent.setText(homeLabel);
        boolean connected = agentState.startsWith("connected:");
        connectAgent.setContentDescription(connected ? "Assistant connected. Open connection details" : homeLabel);

        workspace.setVisibility(connected ? View.VISIBLE : View.GONE);
        homeTitle.setVisibility(!connected && homeMode && interactiveSurface == null ? View.VISIBLE : View.GONE);
        if (connected != (connectAgent.getParent() == hero)) {
            ((android.view.ViewGroup)connectAgent.getParent()).removeView(connectAgent);
            if (connected) {
                hero.setPadding(dp(16),0,dp(12),0);
                harnessConnection.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
                hero.addView(connectAgent,new LinearLayout.LayoutParams(-2,dp(48)));
            } else {
                hero.setPadding(0,0,0,0);
                harnessConnection.setLayoutParams(new LinearLayout.LayoutParams(-1,-2));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(232),-2);
                params.gravity = Gravity.CENTER_HORIZONTAL;
                homeContent.addView(connectAgent,homeContent.indexOfChild(savedApps),params);
            }
        }
        connectAgent.setTextSize(connected ? 14 : 16);
        connectAgent.setTextColor(connected ? Color.rgb(65,39,82) : Color.WHITE);
        connectAgent.setBackground(connected ? rounded(Color.rgb(226,207,238),24) : rounded(Color.rgb(91,56,111),24));
        animateConnectionWidth(connected,false);
        if (!connected) {
            taskInput.setText("");
            lastRequest.setText("");
            lastRequest.setVisibility(View.GONE);
        } else if (newlyConnected) signalIn(workspace, 14);
        joltButton.setConnected(connected);
        joltButton.setContentDescription("Jolt menu · " + toolbarLabel + (connected && harnessProfile != null ? " · " + harnessProfile.name + " (unverified)" : ""));
        connectionNotice.setText(connectionNoticeText);
        connectionNotice.setVisibility(homeMode && interactiveSurface == null && connectionNoticeText != null ? View.VISIBLE : View.GONE);
        homeWelcome.setVisibility(homeMode && interactiveSurface == null && !assistantConnectedOnce ? View.VISIBLE : View.GONE);
        updateInvitationDetails();
    }

    private String invitationExpiryLabel() {
        long deadline = agent == null ? 0 : agent.inviteExpiry();
        return deadline > 0 ? "Expires at " + android.text.format.DateFormat.format(android.text.format.DateFormat.is24HourFormat(this) ? "HH:mm:ss" : "h:mm:ss a", deadline) : "";
    }

    private void updateInvitationDetails() {
        boolean waiting = homeMode && interactiveSurface == null && ("invite-ready".equals(agentState) || "invite-copied".equals(agentState));
        String expiry = waiting ? invitationExpiryLabel() : "";
        invitationExpiry.setText(expiry);
        invitationExpiry.setVisibility(expiry.isEmpty() ? View.GONE : View.VISIBLE);
        cancelInvitation.setVisibility(waiting ? View.VISIBLE : View.GONE);
    }

    private void animateConnectionWidth(boolean connected, boolean newlyConnected) {
        if (connectionWidthAnimation != null) {
            connectionWidthAnimation.cancel();
            connectionWidthAnimation = null;
        }
        int expandedWidth = dp(232);
        int compactWidth = Math.min(expandedWidth, Math.max(dp(112),
            (int) Math.ceil(connectAgent.getPaint().measureText("✓ Connected ›")) + dp(40)));
        if (!connected || !newlyConnected || !homeMode || !foreground || !ValueAnimator.areAnimatorsEnabled()) {
            setConnectionWidth(connected ? compactWidth : expandedWidth);
            return;
        }
        // The check is shown only when AgentPeer reports an authenticated channel.
        // Keep the compact control tappable during and after its transition.
        connectionWidthAnimation = ValueAnimator.ofInt(expandedWidth, compactWidth);
        connectionWidthAnimation.setDuration(330);
        connectionWidthAnimation.setInterpolator(new android.view.animation.DecelerateInterpolator());
        connectionWidthAnimation.addUpdateListener(animation -> setConnectionWidth((Integer) animation.getAnimatedValue()));
        connectionWidthAnimation.start();
    }

    private void setConnectionWidth(int width) {
        android.view.ViewGroup.LayoutParams layout = connectAgent.getLayoutParams();
        if (layout.width != width) {
            layout.width = width;
            connectAgent.setLayoutParams(layout);
        }
    }

    private void dismissAgentMenu() {
        if (agentMenu != null) {
            agentMenu.dismiss();
            agentMenu = null;
        }
    }

    private void showAgentMenu() {
        if (agent == null || !foreground) return;
        if ("approval-pending".equals(agentState)) {
            dismissAgentMenu();
            agent.reviewPendingConnection();
            return;
        }
        if (agentMenu != null && agentMenu.isShowing()) return;
        if ("invite-ready".equals(agentState) || "invite-copied".equals(agentState)) {
            boolean copied = "invite-copied".equals(agentState);
            String expiry = invitationExpiryLabel();
            if (!expiry.isEmpty()) expiry = "\n\n" + expiry + ".";
            agentMenu = new AlertDialog.Builder(this).setTitle(copied ? "Waiting for agent" : "Invite assistant")
                .setMessage((copied ? INVITATION_HINT : "Copy this invitation to a trusted chat. Approve here.") + expiry)
                .setNegativeButton("Cancel connection", (dialog, which) -> agent.stopByOwner())
                .setNeutralButton("Jolt settings", (dialog, which) -> new Handler(Looper.getMainLooper()).post(this::agentJoltSettings))
                .setPositiveButton("Copy invitation", (dialog, which) -> {
                    if (agent.copyInvite()) {
                        boolean canAlert = agent.pendingBackgroundWatchStarted() && ((Settings.canDrawOverlays(this) && PendingAgentRequestService.joltPreparationStarted(agent))
                            || AgentSessionService.notificationsVisible(this, "agent-invitation-alert"));
                        if (!canAlert) {
                            if (agent.pendingBackgroundWatchStarted() && !Settings.canDrawOverlays(this)
                                && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                                != android.content.pm.PackageManager.PERMISSION_GRANTED)
                                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 493);
                        }
                        Toast.makeText(this, "Invitation copied", Toast.LENGTH_SHORT).show();
                    }
                    else Toast.makeText(this, "Invitation unavailable", Toast.LENGTH_SHORT).show();
                }).show();
            return;
        }
        if ("pairing-revoking".equals(agentState)) {
            agentMenu = new AlertDialog.Builder(this).setTitle("Pairing revocation pending")
                .setMessage(agent.revocationUnresolved() ? "Local agent access ended. The revocation credential could not be saved. Server revocation remains unconfirmed; revoke from the paired machine if needed."
                    : "Local agent access ended. Tether will retry server revocation when connected.")
                .setNegativeButton("Done", null)
                .setPositiveButton("Connect once", (dialog, which) -> startAgentInvitation()).show();
            return;
        }
        if (!"stopped".equals(agentState) && !"invite-expired".equals(agentState) && !"failed".equals(agentState)) {
            agentMenu = new AlertDialog.Builder(this).setTitle("Assistant connection")
                .setMessage(agentState.startsWith("connected:")
                    ? (agentState.endsWith(":session") ? "Session control granted. " : "Ask each time enabled. ")
                        + (agent.hasPairing() ? "Paired until revoked. Leaving Tether pauses page control. Disconnect revokes pairing."
                            : agent.backgroundAllowed() ? "Leaving pauses page control. Jolt stays connected." : agent.keepsSession() ? "Control pauses while you’re away and resumes when you return." : "Leaving Tether ends access.")
                    : agent.hasPairing() ? "Paired with the approved agent. Reconnecting when available. Disconnect revokes pairing."
                    : "creating-room".equals(agentState) ? "Preparing a private invitation."
                    : "Establishing the approved connection.")
                .setNeutralButton("Jolt settings", (dialog, which) -> new Handler(Looper.getMainLooper()).post(this::agentJoltSettings))
                .setNegativeButton("Keep", null).setPositiveButton("Disconnect", (dialog, which) -> agent.stopByOwner()).show();
            return;
        }
        startAgentInvitation();
    }

    private void startAgentInvitation() {
        if (Build.VERSION.SDK_INT < 33) {
            new AlertDialog.Builder(this).setMessage("Private invitation copying requires Android 13 or later.").setPositiveButton("OK", null).show();
            return;
        }
        if (BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) {
            new AlertDialog.Builder(this).setMessage("Assistant connection is not available in this build yet.").setPositiveButton("OK", null).show();
            return;
        }
        if (!agent.start(BuildConfig.AGENT_SIGNALING_ORIGIN, BuildConfig.AGENT_STUN_SERVER.isEmpty() ? null : BuildConfig.AGENT_STUN_SERVER))
            Toast.makeText(this, "Assistant connection is unavailable", Toast.LENGTH_SHORT).show();
    }

    private void goBack() {
        if (interactiveSurface != null) closeInteractiveContent();
        else if (!homeMode && web.canGoBack()) web.goBack();
        else showHome();
    }

    private void updateHarnessConnection() {
        boolean show = HarnessConnectionView.isVisibleState(agentState);
        harnessConnection.update(agentState, harnessProfile);
        harnessConnection.setVisibility(show ? View.VISIBLE : View.GONE);
        homeJolt.setVisibility(show ? View.GONE : View.VISIBLE);
        hero.getLayoutParams().height = show ? -2 : dp(132);
        hero.requestLayout();
        harnessConnection.setActive(foreground && show && homeMode && interactiveSurface == null);
        homeJolt.setAwake(foreground && !show && homeMode && interactiveSurface == null);
    }

    private void updateMode() {
        boolean presentation = interactiveSurface != null;
        boolean visible = homeMode && !presentation;
        int visibility = visible ? View.VISIBLE : View.GONE;
        browserToolbar.setVisibility(visible ? View.GONE : View.VISIBLE);
        browserToolbar.setPadding(dp(10), dp(presentation ? 2 : 8), dp(10), dp(presentation ? 2 : 8));
        browserBack.setText(presentation ? "×" : "‹");
        browserBack.setContentDescription(presentation ? "Close" : "Back");
        cardTitle.setVisibility(presentation ? View.VISIBLE : View.GONE);
        address.setVisibility(presentation || visible ? View.GONE : View.VISIBLE);
        browserToolbar.setGravity(presentation ? Gravity.END | Gravity.CENTER_VERTICAL : Gravity.CENTER_VERTICAL);
        homeScroll.setVisibility(visibility);
        buildLabel.setVisibility(visibility);
        homeTitle.setVisibility(visible && !agentState.startsWith("connected:") ? View.VISIBLE : View.GONE);
        homeWelcome.setVisibility(visible && !assistantConnectedOnce ? View.VISIBLE : View.GONE);
        homeMenu.setVisibility(visibility);
        shareButton.setVisibility(visible ? View.VISIBLE : View.GONE);
        hero.setVisibility(visibility);
        connectAgent.setVisibility(visibility);
        connectionNotice.setVisibility(visible && connectionNoticeText != null ? View.VISIBLE : View.GONE);
        updateInvitationDetails();
        homeJolt.setAwake(visible && !HarnessConnectionView.isVisibleState(agentState));
        harnessConnection.setActive(foreground && visible && HarnessConnectionView.isVisibleState(agentState));
    }
    private boolean sendGuestChoice(String participantId, String name, String option) {
        if (!foreground || agent == null || currentDecisionOptions == null || currentDecisionEpoch != agentSessionEpoch || !currentDecisionOptions.contains(option)) return false;
        if (!agent.sendViewerChoice(participantId, name, option)) return false;
        Toast.makeText(this, name + " chose " + option, Toast.LENGTH_SHORT).show();
        closeInteractiveContent();
        return true;
    }

    boolean showInteractiveContent(String source, java.util.function.Consumer<String> onSuggestion) {
        return showInteractiveContent(source, onSuggestion, null);
    }
    private boolean showInteractiveContent(String source, java.util.function.Consumer<String> onSuggestion, java.util.Set<String> decisionChoices) {
        if (!foreground || isFinishing() || isDestroyed()) return false;
        closeInteractiveContent();
        // Leave the browser's text editor before presenting a card with its own controls.
        ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(web.getWindowToken(), 0);
        web.clearFocus();
        address.clearFocus();
        try {
            interactiveRenderer = new TetherOpenUI(this, suggestion -> {
                if (decisionChoices != null) {
                    if (decisionChoices.contains(suggestion)) onSuggestion.accept(suggestion);
                    return;
                }
                new AlertDialog.Builder(this).setTitle("Send this suggestion?").setMessage(suggestion)
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Send", (dialog, which) -> onSuggestion.accept(suggestion)).show();
            });
            interactiveSurface = new LinearLayout(this);
            interactiveSurface.setOrientation(LinearLayout.VERTICAL);
            interactiveSurface.setBackgroundColor(Color.rgb(239, 224, 247));
            cardTitle.setText(decisionChoices == null ? "Review" : "Choose an option");
            cardTitle.setContentDescription(null);
            signalIn(interactiveSurface, 18);
            interactiveSurface.addView(interactiveRenderer.getView(), new LinearLayout.LayoutParams(-1, 0, 1));
            browserSurface.addView(interactiveSurface, new FrameLayout.LayoutParams(-1, -1));
            updateMode();
            currentDecisionOptions = decisionChoices;
            currentDecisionEpoch = agentSessionEpoch;
            interactiveRenderer.render(source, false);
            if (directViewer != null) directViewer.pageChanged();
            return true;
        } catch (UnsupportedOperationException | IllegalArgumentException error) {
            closeInteractiveContent();
            Toast.makeText(this, "Interactive content is unavailable", Toast.LENGTH_SHORT).show();
            return false;
        }
    }
    void refreshApps() {
        int revision = ++shelfGeneration;
        LocalSurface.listApps(this, (titles,files) -> {
            if (revision != shelfGeneration) return;
            savedApps.removeAllViews();
            savedApps.setVisibility(files.isEmpty() ? View.GONE : View.VISIBLE);
            if (files.isEmpty()) return;
            TextView heading = new TextView(this);
            heading.setText("Apps");
            heading.setTextSize(18);
            heading.setTextColor(Color.rgb(65,39,82));
            heading.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            heading.setPadding(dp(4),dp(6),0,dp(10));
            savedApps.addView(heading);
            for (int i=0; i<files.size(); i++) {
                java.io.File file = files.get(i);
                Button launch = new Button(this);
                launch.setText(titles.get(i));
                launch.setAllCaps(false);
                launch.setTextSize(17);
                launch.setTextColor(Color.rgb(65,39,82));
                launch.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
                launch.setBackground(rounded(Color.rgb(252,247,254), 18));
                launch.setPadding(dp(18),dp(10),dp(18),dp(10));
                launch.setCompoundDrawablesRelativeWithIntrinsicBounds(0,0,android.R.drawable.ic_media_play,0);
                launch.setOnClickListener(v -> LocalSurface.open(this,file));
                LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(-1,-2);
                row.bottomMargin = dp(8);
                launch.setMinHeight(dp(60));
                savedApps.addView(launch,row);
            }
        });
    }

    boolean showSurface(JSONObject doc, boolean agentRequest) {
        if (!foreground || isFinishing() || isDestroyed()) return false;
        try {
            if ("patch".equals(doc.optString("format"))) {
                return localSurface != null && currentDecisionEpoch == agentSessionEpoch && localSurface.patch(doc);
            }
            LocalSurface next = new LocalSurface(this, doc);
            closeInteractiveContent();
            localSurface = next;
            currentDecisionEpoch = agentSessionEpoch;
            interactiveSurface = new LinearLayout(this);
            interactiveSurface.setOrientation(LinearLayout.VERTICAL);
            cardTitle.setText(next.title);
            interactiveSurface.addView(next.view, new LinearLayout.LayoutParams(-1,-1));
            browserSurface.addView(interactiveSurface,new FrameLayout.LayoutParams(-1,-1));
            updateMode();
            signalIn(interactiveSurface,18);
            if (agentRequest && next.app) next.save(this, doc);
            if (directViewer != null) directViewer.pageChanged();
            return true;
        } catch (Exception invalid) {
            Toast.makeText(this, "Could not open this content", Toast.LENGTH_SHORT).show();
            return false;
        }
    }
    private void closeInteractiveContent() {
        if (localSurface != null) {
            interactiveSurface.removeView(localSurface.view);
            localSurface.view.stopLoading();
            localSurface.view.destroy();
            localSurface = null;
        }
        boolean hadInteractiveContent = interactiveSurface != null;
        currentDecisionOptions = null;
        if (interactiveRenderer != null) {
            View content = interactiveRenderer.getView();
            if (content.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) content.getParent()).removeView(content);
            interactiveRenderer.destroy();
            interactiveRenderer = null;
        }
        if (interactiveSurface != null) { browserSurface.removeView(interactiveSurface); interactiveSurface = null; }
        if (hadInteractiveContent && !isFinishing() && !isDestroyed()) {
            if (agentActivityShown) {
                if (authoredAgentMessage == null) clearAgentMessage();
                else {
                    agentActivityShown = false;
                    agentMessageRow.setVisibility(View.VISIBLE);
                    agentReplyActions.setVisibility(View.VISIBLE);
                    String text = "Jolt · " + authoredAgentMessage;
                    agentMessage.setText(text);
                    agentMessage.setContentDescription(text);
                    if (joltActive) JoltOverlayControl.clearAgentMessage(this);
                }
            }
            if (directViewer != null) directViewer.pageChanged();
            updateMode();
        }
    }
    private void requestJolt() {
        if (joltActive) {
            new AlertDialog.Builder(this).setTitle("Jolt is on")
                .setMessage("Jolt can float over your apps. Android may hide overlays on protected screens.")
                .setNegativeButton("Keep floating", null)
                .setPositiveButton("Dismiss Jolt", (ignored, which) -> stopService(new Intent(this, JoltService.class)))
                .show();
            return;
        }
        if (Settings.canDrawOverlays(this)) { startJolt(); return; }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Keep Jolt nearby?")
            .setMessage("Allow Jolt to float over other apps.")
            .setNegativeButton("Later", null)
            .setNeutralButton("Help", (ignored, which) -> showRestrictedHelp())
            .setPositiveButton("Continue", (ignored, which) -> openOverlaySettings())
            .show();
        if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(rounded(Color.rgb(248, 238, 252), 22));
        Button primary = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        primary.setAllCaps(false); primary.setTextColor(Color.WHITE); primary.setBackground(rounded(Color.rgb(91, 56, 111), 12));
        primary.setPadding(dp(16), 0, dp(16), 0);
        for (int action : new int[]{AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL}) {
            Button secondary = dialog.getButton(action);
            secondary.setAllCaps(false); secondary.setTextColor(Color.rgb(91, 56, 111));
        }
    }
    private void openOverlaySettings() {
        awaitingOverlayPermission = true;
        try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); }
        catch (android.content.ActivityNotFoundException | SecurityException error) {
            awaitingOverlayPermission = false;
            showRestrictedHelp();
        }
    }
    private void showRestrictedHelp() {
        AlertDialog help = new AlertDialog.Builder(this)
            .setTitle("Permission blocked?")
            .setMessage("In App info, choose Allow restricted settings from the menu, then return to Tether.")
            .setNegativeButton("Later", null)
            .setPositiveButton("App settings", (ignored, which) -> {
                awaitingAppInfo = true;
                try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
                catch (android.content.ActivityNotFoundException | SecurityException error) {
                    awaitingAppInfo = false;
                    Toast.makeText(this, "Open tether in your phone's app settings", Toast.LENGTH_LONG).show();
                }
            }).show();
        if (help.getWindow() != null) help.getWindow().setBackgroundDrawable(rounded(Color.rgb(248, 238, 252), 22));
    }
    private final Handler updateHandler = new Handler(Looper.getMainLooper());
    private final Runnable updatePoll = new Runnable() {
        @Override public void run() {
            if (!foreground || isFinishing() || isDestroyed()) return;
            TetherUpdates.checkQuietly(MainActivity.this);
            updateHandler.postDelayed(this, 5 * 60_000L);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        updateHandler.removeCallbacks(updatePoll);
        updateHandler.post(updatePoll);
        if (agentListener != null) { agent = AgentRendezvous.attach(this, web, agentListener, AgentSessionService.backgroundLifecycle()); agent.onForeground(); updateInvitationDetails(); }
        if (directViewer != null) directViewer.onForeground();
        consumeAgentLink();
        if (pairingOverlayRequested) { pairingOverlayRequested = false; requestPairingNotifications(); }
        if (pairingNotificationSettingsRequested) { pairingNotificationSettingsRequested = false; finishPairingPermissions(AgentSessionService.notificationsVisible(this)); }
        refreshJoltState();
        if (joltButton != null) joltButton.setAwake(true);
        if (homeJolt != null) homeJolt.setAwake(hero.getVisibility() == View.VISIBLE && !HarnessConnectionView.isVisibleState(agentState));
        if (harnessConnection != null) harnessConnection.setActive(hero.getVisibility() == View.VISIBLE && HarnessConnectionView.isVisibleState(agentState));
        if (awaitingAppInfo) {
            awaitingAppInfo = false;
            getWindow().getDecorView().post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (Settings.canDrawOverlays(this)) startJolt(); else openOverlaySettings();
            });
        } else if (awaitingOverlayPermission) {
            awaitingOverlayPermission = false;
            getWindow().getDecorView().post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (Settings.canDrawOverlays(this)) startJolt(); else showRestrictedHelp();
            });
        }
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (foreground) consumeAgentLink();
    }

    private void consumeAgentLink() {
        Intent incoming = getIntent();
        if (incoming == null || !Intent.ACTION_VIEW.equals(incoming.getAction())) return;
        android.net.Uri uri = incoming.getData();
        // Do not retain the capability in this Activity's Intent, saved state or clipboard.
        incoming.setData(null);
        setIntent(new Intent(this, MainActivity.class));
        if (uri == null || agent == null || !agent.adoptAgentLink(uri.toString())) {
            Toast.makeText(this, "Invitation expired, invalid, or another agent is active", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onStop() {
        updateHandler.removeCallbacks(updatePoll);
        super.onStop();
    }

    @Override protected void onPause() { foreground = false; dismissAgentMenu(); if (agent != null) agent.detach(this); if (sharing != null) sharing.stop(); if (directViewer != null) directViewer.onBackground(); if (joltButton != null) joltButton.setAwake(false); if (homeJolt != null) homeJolt.setAwake(false); if (harnessConnection != null) harnessConnection.setActive(false); super.onPause(); }
    private void startJolt() { startForegroundService(new Intent(this, JoltService.class)); }
    private void setJoltActive(boolean active) {
        joltActive = active;
        if (homeJolt != null) homeJolt.setContentDescription("Jolt settings");
    }
    private void refreshJoltState() {
        if (!Settings.canDrawOverlays(this) || !joltRunning()) { setJoltActive(false); return; }
        ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override protected void onReceiveResult(int resultCode, Bundle data) { setJoltActive(resultCode == 1); }
        };
        try { startService(new Intent(this, JoltService.class).setAction(JoltService.QUERY_STATE).putExtra("stateReply", receiver)); }
        catch (RuntimeException unavailable) { setJoltActive(false); }
    }
    private boolean joltRunning() {
        ActivityManager manager = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        for (ActivityManager.RunningServiceInfo info : manager.getRunningServices(Integer.MAX_VALUE))
            if (JoltService.class.getName().equals(info.service.getClassName()) && getPackageName().equals(info.service.getPackageName())) return true;
        return false;
    }
    private void installSignalBridge() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return;
        WebViewCompat.addWebMessageListener(web, "joltNative", Collections.singleton(RADIO_ORIGIN), (view, message, origin, mainFrame, reply) -> {
            String id;
            try {
                JSONObject request = new JSONObject(message.getData());
                id = request.getString("id");
                if (!"signal".equals(request.getString("op")) || request.length() != 2 || !UUID.fromString(id).toString().equals(id)) return;
            } catch (Exception invalid) { return; }
            final String requestId = id;
            java.util.function.Consumer<Boolean> respond = ok -> {
                try { reply.postMessage(new JSONObject().put("id", requestId).put("ok", ok).toString()); } catch (Exception ignored) {}
            };
            if (!mainFrame || !RADIO_ORIGIN.equals(origin.toString()) || !foreground || !getPreferences(MODE_PRIVATE).getBoolean("joltSoundEnabled", true)) {
                respond.accept(false); return;
            }
            if (Settings.canDrawOverlays(this) && joltRunning()) {
                ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
                    @Override protected void onReceiveResult(int resultCode, Bundle data) { respond.accept(resultCode == 1); }
                };
                try { startForegroundService(new Intent(this, JoltService.class).setAction(JoltService.SIGNAL).putExtra("soundEnabled", true).putExtra("signalReply", receiver)); }
                catch (RuntimeException unavailable) { respond.accept(false); }
            } else {
                boolean played = joltSound.play(JoltSound.Cue.ATTENTION, true);
                if (played) joltButton.react();
                respond.accept(played);
            }
        });
    }
    @Override public void onBackPressed() { if (interactiveSurface != null) closeInteractiveContent(); else if (!homeMode) goBack(); else super.onBackPressed(); }
    @Override public void onSaveInstanceState(Bundle state) {
        state.putBoolean("homeMode", homeMode);
        state.putBoolean("awaitingOverlayPermission", awaitingOverlayPermission);
        state.putBoolean("awaitingAppInfo", awaitingAppInfo);
        state.putBoolean("pairingOverlayRequested", pairingOverlayRequested);
        state.putBoolean("pairingNotificationSettingsRequested", pairingNotificationSettingsRequested);
        super.onSaveInstanceState(state); web.saveState(state);
    }
    @Override public void onDestroy() { closeInteractiveContent(); unregisterReceiver(joltState); if (agent != null) agent.destroyActivity(this); if (sharing != null) sharing.close(); if (directViewer != null) directViewer.close(); joltSound.close(); if (web.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) web.getParent()).removeView(web); web.destroy(); super.onDestroy(); }
    private GradientDrawable rounded(int color, int radius) { GradientDrawable d = new GradientDrawable(); d.setColor(color); d.setCornerRadius(dp(radius)); return d; }
    private int dp(int n) { return (int)(getResources().getDisplayMetrics().density * n + .5f); }
}
