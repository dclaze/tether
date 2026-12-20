package chat.dclaze.tether.browser;

import android.test.ActivityInstrumentationTestCase2;
import android.content.Intent;
import android.app.ActivityManager;
import android.view.KeyEvent;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the production origin-scoped WebView bridge with a local intercepted document. */
@SuppressWarnings("deprecation")
public class JoltBridgeTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public JoltBridgeTest() { super(MainActivity.class); }

    public void testSignalFromTrustedMainFrame() throws Exception {
        MainActivity activity = getActivity();
        getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        Field field = MainActivity.class.getDeclaredField("web"); field.setAccessible(true);
        WebView web = (WebView) field.get(activity);
        CountDownLatch loaded = new CountDownLatch(1);
        String html = "<!doctype html><div id='result'>pending</div><script>"
            + "if(!window.joltNative){document.getElementById('result').textContent='missing'}else{"
            + "joltNative.onmessage=e=>document.getElementById('result').textContent=JSON.parse(e.data).ok?'played':'rejected';"
            + "joltNative.postMessage(JSON.stringify({op:'signal',id:'12345678-1234-4234-8234-123456789abc'}))}</script>";
        getInstrumentation().runOnMainSync(() -> {
            web.setWebViewClient(new WebViewClient() {
                @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
                    return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
                }
                @Override public void onPageFinished(WebView view, String url) { loaded.countDown(); }
            });
            web.loadUrl("https://radio-club-study-2026.dclaze.chatgpt.site/test-fixture");
        });
        assertTrue("fixture did not load", loaded.await(15, TimeUnit.SECONDS));
        AtomicReference<String> result = new AtomicReference<>();
        for (int i = 0; i < 50; i++) {
            CountDownLatch response = new CountDownLatch(1);
            getInstrumentation().runOnMainSync(() -> web.evaluateJavascript("document.getElementById('result').textContent", value -> { result.set(value); response.countDown(); }));
            assertTrue(response.await(2, TimeUnit.SECONDS));
            if (!"\"pending\"".equals(result.get())) break;
            Thread.sleep(100);
        }
        assertEquals("the local native sound signal must be accepted", "\"played\"", result.get());
        getInstrumentation().runOnMainSync(() -> {
            activity.getPreferences(0).edit().putBoolean("joltSoundEnabled", false).commit();
            web.evaluateJavascript("document.getElementById('result').textContent='pending'; joltNative.postMessage(JSON.stringify({op:'signal',id:'22345678-1234-4234-8234-123456789abc'}))", null);
        });
        result.set(null);
        for (int i = 0; i < 50; i++) {
            CountDownLatch response = new CountDownLatch(1);
            getInstrumentation().runOnMainSync(() -> web.evaluateJavascript("document.getElementById('result').textContent", value -> { result.set(value); response.countDown(); }));
            assertTrue(response.await(2, TimeUnit.SECONDS));
            if (!"\"pending\"".equals(result.get())) break;
            Thread.sleep(100);
        }
        assertEquals("muting the app must reject a site signal", "\"rejected\"", result.get());
        getInstrumentation().getUiAutomation().executeShellCommand("appops set " + activity.getPackageName() + " SYSTEM_ALERT_WINDOW allow").close();
        getInstrumentation().runOnMainSync(() -> {
            activity.getPreferences(0).edit().putBoolean("joltSoundEnabled", true).commit();
            activity.startForegroundService(new Intent(activity, JoltService.class));
        });
        Thread.sleep(1000); // Allow the separate test-only overlay process to attach.
        ActivityManager manager = (ActivityManager) activity.getSystemService("activity");
        assertTrue("overlay service must be running", manager.getRunningServices(Integer.MAX_VALUE).stream()
            .anyMatch(info -> JoltService.class.getName().equals(info.service.getClassName()) && info.foreground));
        getInstrumentation().runOnMainSync(() -> web.evaluateJavascript("document.getElementById('result').textContent='pending'; joltNative.postMessage(JSON.stringify({op:'signal',id:'32345678-1234-4234-8234-123456789abc'}))", null));
        result.set(null);
        for (int i = 0; i < 50; i++) {
            CountDownLatch response = new CountDownLatch(1);
            getInstrumentation().runOnMainSync(() -> web.evaluateJavascript("document.getElementById('result').textContent", value -> { result.set(value); response.countDown(); }));
            assertTrue(response.await(2, TimeUnit.SECONDS));
            if (!"\"pending\"".equals(result.get())) break;
            Thread.sleep(100);
        }
        assertEquals("floating Jolt must acknowledge its own sound", "\"played\"", result.get());
    }
}
