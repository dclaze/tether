package chat.dclaze.tether.browser;

import android.content.Context;
import android.os.Looper;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class TetherOpenUI {
    private static final String ORIGIN = "https://tether-openui.invalid";
    private static final String BASE = ORIGIN + "/assets/tether-openui/";
    private static final Set<String> ASSETS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            BASE + "index.html", BASE + "openui-bundle.min.js", BASE + "openui-styles.css",
            BASE + "tether-openui.js", BASE + "tether.css")));

    public interface Listener {
        void onUserSuggestion(String text);
    }

    private final WebView webView;
    private final Listener listener;
    private JavaScriptReplyProxy reply;
    private String source = "";
    private boolean streaming;
    private boolean destroyed;

    public TetherOpenUI(Context context, Listener listener) {
        requireMainThread();
        if (listener == null) throw new IllegalArgumentException("listener required");
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            throw new UnsupportedOperationException("Origin-restricted WebView messaging unavailable");
        }
        this.listener = listener;
        webView = new WebView(context);
        webView.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);
        settings.setDomStorageEnabled(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .setDomain("tether-openui.invalid")
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(context))
                .build();
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if ("GET".equals(request.getMethod()) && ASSETS.contains(request.getUrl().toString())) {
                    WebResourceResponse response = loader.shouldInterceptRequest(request.getUrl());
                    if (response != null) return response;
                }
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked",
                        Collections.singletonMap("Cache-Control", "no-store"),
                        new ByteArrayInputStream(new byte[0]));
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }
        });
        WebViewCompat.addWebMessageListener(webView, "TetherOpenUIBridge",
                Collections.singleton(ORIGIN), (view, message, origin, isMainFrame, proxy) -> {
                    if (destroyed || !isMainFrame || !ORIGIN.equals(origin.toString())) return;
                    receive(message, proxy);
                });
        webView.loadUrl(BASE + "index.html");
    }

    public View getView() {
        requireMainThread();
        return webView;
    }

    public void render(String openUiLang, boolean isStreaming) {
        requireMainThread();
        if (destroyed) throw new IllegalStateException("renderer destroyed");
        if (openUiLang == null || openUiLang.length() > 16384) {
            throw new IllegalArgumentException("OpenUI source must be at most 16384 characters");
        }
        source = openUiLang;
        streaming = isStreaming;
        sendRender();
    }

    public void destroy() {
        requireMainThread();
        if (destroyed) return;
        destroyed = true;
        reply = null;
        webView.stopLoading();
        webView.destroy();
    }

    private void receive(WebMessageCompat message, JavaScriptReplyProxy proxy) {
        String raw = message.getData();
        if (raw == null || raw.length() > 8192) return;
        try {
            JSONObject object = new JSONObject(raw);
            Object type = object.opt("type");
            if ("ready".equals(type)) {
                reply = proxy;
                sendRender();
            } else if ("suggestion".equals(type) && reply != null && !streaming) {
                Object text = object.opt("text");
                if (text instanceof String && !((String) text).isEmpty() && ((String) text).length() <= 4096) {
                    listener.onUserSuggestion((String) text);
                }
            }
        } catch (JSONException ignored) {
        }
    }

    private void sendRender() {
        if (reply == null) return;
        try {
            reply.postMessage(new JSONObject().put("type", "render")
                    .put("source", source).put("isStreaming", streaming).toString());
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("TetherOpenUI must be used on the main thread");
        }
    }
}
