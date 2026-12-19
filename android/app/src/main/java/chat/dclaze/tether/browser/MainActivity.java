package chat.dclaze.tether.browser;

import android.app.Activity;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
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

public final class MainActivity extends Activity {
    private WebView web;
    private EditText address;
    private ProgressBar progress;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(248, 245, 250));
        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setPadding(dp(10), dp(6), dp(10), dp(6));
        Button back = new Button(this);
        back.setText("‹"); back.setContentDescription("Back");
        back.setOnClickListener(v -> goBack());
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        address = new EditText(this);
        address.setSingleLine(true);
        address.setTextSize(15);
        address.setHint("Search or enter a website");
        address.setSelectAllOnFocus(true);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        address.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_GO || event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_UP) { navigate(); return true; }
            return false;
        });
        toolbar.addView(address, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button go = new Button(this); go.setText("Go");
        go.setOnClickListener(v -> navigate());
        toolbar.addView(go, new LinearLayout.LayoutParams(dp(60), dp(48)));
        root.addView(toolbar);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100); progress.setVisibility(View.GONE);
        root.addView(progress, new LinearLayout.LayoutParams(-1, dp(3)));
        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportMultipleWindows(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                if ("https".equalsIgnoreCase(scheme)) return false;
                Toast.makeText(MainActivity.this, "This preview opens HTTPS links only", Toast.LENGTH_SHORT).show();
                return true;
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (url != null && !url.startsWith("https://tether.invalid/")) address.setText(url);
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
        if (state == null || web.restoreState(state) == null) showHome();
    }

    private void showHome() {
        String html = "<!doctype html><html><meta name='viewport' content='width=device-width, initial-scale=1'>"
            + "<style>body{font:16px system-ui;margin:0;background:#f8f5fa;color:#2d2532}main{max-width:34em;margin:auto;padding:16vh 28px}h1{font-size:48px;letter-spacing:-.08em;margin:0}p{line-height:1.5;color:#64566b}.tag{font-size:12px;letter-spacing:.12em;text-transform:uppercase;color:#79568b}</style>"
            + "<main><span class='tag'>Early browser preview</span><h1>tether</h1><p>A starting point for a new kind of browser. Enter a website or search above.</p><p>Jolt, agent connections, OpenUI and cross-app floating are still being developed.</p></main></html>";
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
        address.clearFocus(); web.loadUrl(url);
    }

    private void goBack() { if (web.canGoBack()) web.goBack(); else showHome(); }
    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else super.onBackPressed(); }
    @Override public void onSaveInstanceState(Bundle state) { super.onSaveInstanceState(state); web.saveState(state); }
    @Override public void onDestroy() { web.destroy(); super.onDestroy(); }
    private int dp(int n) { return (int)(getResources().getDisplayMetrics().density * n + .5f); }
}
