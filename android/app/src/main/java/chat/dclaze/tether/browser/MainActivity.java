package chat.dclaze.tether.browser;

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
    private ProgressBar progress;
    private boolean awaitingOverlayPermission;
    private boolean awaitingAppInfo;
    private JoltView joltButton;
    private JoltView homeJolt;
    private LinearLayout hero;
    private LinearLayout soundControls;
    private JoltSound joltSound;
    private Button homeAction;
    private boolean foreground;
    private boolean joltActive;
    private final BroadcastReceiver joltState = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (JoltService.STATE_CHANGED.equals(intent.getAction())) setJoltActive(intent.getBooleanExtra("active", false));
        }
    };
    private static final String RADIO_ORIGIN = "https://radio-club-study-2026.dclaze.chatgpt.site";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        joltSound = new JoltSound(this);
        if (state != null) {
            awaitingOverlayPermission = state.getBoolean("awaitingOverlayPermission");
            awaitingAppInfo = state.getBoolean("awaitingAppInfo");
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
        toolbar.setPadding(dp(10), dp(8), dp(10), dp(8));
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackgroundColor(Color.rgb(91, 56, 111));
        Button back = new Button(this);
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
        joltButton = new JoltView(this);
        joltButton.setContentDescription("Show floating Jolt");
        joltButton.setOnClickListener(v -> requestJolt());
        toolbar.addView(joltButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        root.addView(toolbar);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100); progress.setProgressTintList(ColorStateList.valueOf(Color.rgb(167, 104, 190))); progress.setVisibility(View.GONE);
        root.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));
        hero = new LinearLayout(this); hero.setGravity(Gravity.CENTER); hero.setPadding(0, dp(20), 0, 0);
        homeJolt = new JoltView(this); homeJolt.setContentDescription("Show floating Jolt"); homeJolt.setOnClickListener(v -> requestJolt());
        hero.addView(homeJolt, new LinearLayout.LayoutParams(dp(164), dp(164)));
        root.addView(hero, new LinearLayout.LayoutParams(-1, dp(184)));
        soundControls = new LinearLayout(this); soundControls.setGravity(Gravity.CENTER);
        Button soundToggle = new Button(this);
        soundToggle.setText(getPreferences(MODE_PRIVATE).getBoolean("joltSoundEnabled", true) ? "Jolt sounds on" : "Jolt sounds off");
        soundToggle.setAllCaps(false);
        soundToggle.setOnClickListener(v -> {
            boolean enabled = !getPreferences(MODE_PRIVATE).getBoolean("joltSoundEnabled", true);
            getPreferences(MODE_PRIVATE).edit().putBoolean("joltSoundEnabled", enabled).apply();
            soundToggle.setText(enabled ? "Jolt sounds on" : "Jolt sounds off");
        });
        Button soundPreview = new Button(this); soundPreview.setText("Try beep"); soundPreview.setAllCaps(false);
        soundPreview.setOnClickListener(v -> {
            homeJolt.react();
            boolean enabled = getPreferences(MODE_PRIVATE).getBoolean("joltSoundEnabled", true);
            if (enabled && Settings.canDrawOverlays(this)) {
                startForegroundService(new Intent(this, JoltService.class).setAction(JoltService.SIGNAL).putExtra("soundEnabled", true));
            } else if (!joltSound.play(JoltSound.Cue.ATTENTION, enabled)) {
                Toast.makeText(this, "Sound is off, muted, or was just played", Toast.LENGTH_SHORT).show();
            }
        });
        soundControls.addView(soundToggle); soundControls.addView(soundPreview); root.addView(soundControls);
        homeAction = new Button(this); homeAction.setText("Make Jolt float"); homeAction.setTextSize(16); homeAction.setAllCaps(false);
        homeAction.setTextColor(Color.rgb(82, 48, 97)); homeAction.setBackground(rounded(Color.rgb(222, 197, 235), 24)); homeAction.setOnClickListener(v -> requestJolt());
        LinearLayout.LayoutParams homeActionLayout = new LinearLayout.LayoutParams(dp(190), dp(48)); homeActionLayout.gravity = Gravity.CENTER_HORIZONTAL; homeActionLayout.setMargins(0, dp(4), 0, dp(4));
        root.addView(homeAction, homeActionLayout);
        TextView controlStatus = new TextView(this);
        controlStatus.setText("Browser control isn't connected yet");
        controlStatus.setTextColor(Color.rgb(104, 79, 118)); controlStatus.setTextSize(13); controlStatus.setGravity(Gravity.CENTER);
        root.addView(controlStatus);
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
            @Override public void onPageFinished(WebView view, String url) {
                boolean isHome = url != null && url.startsWith("https://tether.invalid/");
                hero.setVisibility(isHome ? View.VISIBLE : View.GONE); homeAction.setVisibility(isHome ? View.VISIBLE : View.GONE); soundControls.setVisibility(isHome ? View.VISIBLE : View.GONE); controlStatus.setVisibility(isHome ? View.VISIBLE : View.GONE); homeJolt.setAwake(isHome);
                if (url != null && !isHome) address.setText(url);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView view, int value) {
                progress.setProgress(value);
                progress.setVisibility(value >= 100 ? View.GONE : View.VISIBLE);
            }
        });
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        IntentFilter stateFilter = new IntentFilter(JoltService.STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(joltState, stateFilter, "chat.dclaze.tether.browser.INTERNAL_STATE", null, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(joltState, stateFilter, "chat.dclaze.tether.browser.INTERNAL_STATE", null);
        if (state == null || web.restoreState(state) == null) showHome();
        if (state == null && !Settings.canDrawOverlays(this) && !getPreferences(MODE_PRIVATE).getBoolean("joltPromptShown", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("joltPromptShown", true).apply();
            root.post(this::requestJolt);
        }
    }

    private void showHome() {
        hero.setVisibility(View.VISIBLE); homeAction.setVisibility(View.VISIBLE); soundControls.setVisibility(View.VISIBLE); homeJolt.setAwake(true); address.setText("");
        String html = "<!doctype html><html><meta name='viewport' content='width=device-width, initial-scale=1'>"
            + "<style>*{box-sizing:border-box}body{font:16px system-ui;margin:0;background:#efe0f7;color:#3c2548}main{max-width:34em;margin:auto;padding:12px 28px;text-align:center}h1{font-size:52px;line-height:1;letter-spacing:-.08em;margin:8px 0 12px}p{line-height:1.5;color:#684f76;margin:8px 0}.tag{font-size:12px;letter-spacing:.12em;text-transform:uppercase;color:#8a5c9e;font-weight:700}.pill{color:#684f76;text-decoration:none;display:inline-block;border:1px solid #c7a8d3;border-radius:100px;padding:9px 16px;margin-top:14px;background:#f8effb}</style>"
            + "<main><span class='tag'>Your browser companion</span><h1>tether</h1><p>Where do you want to go?</p></main></html>";
        web.loadDataWithBaseURL("https://tether.invalid/", html, "text/html", "UTF-8", null);
    }

    private void navigate() {
        String input = address.getText().toString().trim();
        if (input.isEmpty()) return;
        String url;
        if (input.startsWith("https://")) url = input;
        else if (input.contains("://")) { Toast.makeText(this, "This preview opens HTTPS links only", Toast.LENGTH_SHORT).show(); return; }
        else if (input.contains(" ") || !input.contains(".")) url = "https://www.google.com/search?q=" + Uri.encode(input);
        else url = "https://" + input;
        ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(address.getWindowToken(), 0);
        address.clearFocus(); hero.setVisibility(View.GONE); homeAction.setVisibility(View.GONE); soundControls.setVisibility(View.GONE); homeJolt.setAwake(false); web.loadUrl(url);
    }

    private void goBack() { if (web.canGoBack()) web.goBack(); else showHome(); }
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
        LinearLayout content = new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL); content.setGravity(Gravity.CENTER); content.setPadding(dp(24), dp(6), dp(24), dp(8));
        JoltView preview = new JoltView(this); preview.setContentDescription("Jolt preview");
        content.addView(preview, new LinearLayout.LayoutParams(dp(112), dp(112)));
        TextView description = new TextView(this); description.setText("Let Jolt stay with you over other apps. Android will ask you to allow this. If Android blocks this preview, open App settings and choose Allow restricted settings from its menu first.");
        description.setTextColor(Color.rgb(66, 39, 83)); description.setTextSize(16); description.setGravity(Gravity.CENTER); description.setPadding(0, dp(8), 0, 0); content.addView(description);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Let Jolt float")
            .setView(content)
            .setNegativeButton("Not now", null)
            .setNeutralButton("Permission blocked?", (ignored, which) -> showRestrictedHelp())
            .setPositiveButton("Open permission", (ignored, which) -> openOverlaySettings())
            .show();
        if (dialog.getWindow() != null) dialog.getWindow().setBackgroundDrawable(rounded(Color.rgb(248, 238, 252), 22));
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
            .setMessage("If Android says tether was denied access, open App info, tap the three-dot menu and choose Allow restricted settings. Return to tether to finish enabling Display over other apps. You stay in control of both choices.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Open App info", (ignored, which) -> {
                awaitingAppInfo = true;
                try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
                catch (android.content.ActivityNotFoundException | SecurityException error) {
                    awaitingAppInfo = false;
                    Toast.makeText(this, "Open tether in your phone's app settings", Toast.LENGTH_LONG).show();
                }
            }).show();
        if (help.getWindow() != null) help.getWindow().setBackgroundDrawable(rounded(Color.rgb(248, 238, 252), 22));
    }
    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        refreshJoltState();
        if (joltButton != null) joltButton.setAwake(true);
        if (homeJolt != null) homeJolt.setAwake(hero.getVisibility() == View.VISIBLE);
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
    @Override protected void onPause() { foreground = false; if (joltButton != null) joltButton.setAwake(false); if (homeJolt != null) homeJolt.setAwake(false); super.onPause(); }
    private void startJolt() { startForegroundService(new Intent(this, JoltService.class)); }
    private void setJoltActive(boolean active) {
        joltActive = active;
        if (homeAction != null) homeAction.setText(active ? "Jolt is on" : "Make Jolt float");
        if (joltButton != null) joltButton.setContentDescription(active ? "Jolt is on; open controls" : "Show floating Jolt");
        if (homeJolt != null) homeJolt.setContentDescription(active ? "Jolt is on; open controls" : "Show floating Jolt");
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
    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else super.onBackPressed(); }
    @Override public void onSaveInstanceState(Bundle state) {
        state.putBoolean("awaitingOverlayPermission", awaitingOverlayPermission);
        state.putBoolean("awaitingAppInfo", awaitingAppInfo);
        super.onSaveInstanceState(state); web.saveState(state);
    }
    @Override public void onDestroy() { unregisterReceiver(joltState); joltSound.close(); web.destroy(); super.onDestroy(); }
    private GradientDrawable rounded(int color, int radius) { GradientDrawable d = new GradientDrawable(); d.setColor(color); d.setCornerRadius(dp(radius)); return d; }
    private int dp(int n) { return (int)(getResources().getDisplayMetrics().density * n + .5f); }
}
