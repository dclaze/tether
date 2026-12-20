package chat.dclaze.tether.browser;

import android.test.ActivityInstrumentationTestCase2;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.webkit.WebView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Run only with the isolated emulator relay fixture build and local relay on port 8789. */
@SuppressWarnings("deprecation")
public final class SharedBrowsingTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public SharedBrowsingTest() { super(MainActivity.class); }
    private static final String BASE = "http://10.0.2.2:8789";

    public void testViewOnlyThenExplicitControlAndStop() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE) return;
        MainActivity activity = getActivity();
        getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        WebView web = (WebView) field(activity, "web");
        SharedBrowsing share = (SharedBrowsing) field(activity, "sharing");
        getInstrumentation().runOnMainSync(() -> web.loadDataWithBaseURL("https://fixture.invalid/",
            "<!doctype html><meta name='viewport' content='width=device-width,initial-scale=1'><style>html,body{background:#ffed00;margin:0}button{width:100vw;height:78vh;background:#ffed00;border:0}input{display:block;width:90vw;height:42px}footer{height:130vh}</style><button onclick='window.taps=(window.taps||0)+1'>Tap fixture</button><input id=ordinary type=text><input id=password type=password><footer></footer>", "text/html", "UTF-8", null));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!"\"Tap fixture\"".equals(js(web, "document.querySelector('button')?.textContent")) && System.nanoTime() < deadline) Thread.sleep(100);
        assertEquals("\"Tap fixture\"", js(web, "document.querySelector('button')?.textContent"));
        mainCall(share, "start", new Class<?>[]{String.class}, BASE);
        Object session = waitForField(share, "session");
        String id = (String) field(session, "id");
        String link = (String) field(session, "viewerUrl");
        String viewerToken = URI.create(link).getFragment().substring("token=".length());
        String path = "/v1/sessions/" + id;
        Thread.sleep(2200);
        getInstrumentation().runOnMainSync(() -> {
            try { ((android.widget.Button) field(share, "share")).performClick(); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        clickText("Viewer invitation (QR)");
        clickText("Close");
        JSONObject member = request("POST", path + "/join", viewerToken, new JSONObject().put("name", "Fixture viewer"));
        String token = member.getString("participantToken"), participant = member.getString("participantId");
        JSONObject frame = waitForFrame(path, token);
        String image = frame.getString("image");
        byte[] bytes = Base64.decode(image.substring(image.indexOf(',') + 1), Base64.DEFAULT);
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        assertNotNull(bitmap);
        assertTrue(bitmap.getWidth() <= 1024 && bitmap.getHeight() <= 1024);
        int center = bitmap.getPixel(bitmap.getWidth()/2, bitmap.getHeight()/3);
        assertTrue("Expected the rendered yellow webpage", android.graphics.Color.red(center) > 180 && android.graphics.Color.green(center) > 150 && android.graphics.Color.blue(center) < 90);
        bitmap.recycle();
        request("POST", path + "/pointer", token, pointer(frame));
        Thread.sleep(1800);
        assertEquals("0", js(web, "window.taps||0"));
        // Exercise the avatar and actual explicit approval dialog.
        LinearLayout avatars = (LinearLayout) field(share, "avatars");
        getInstrumentation().runOnMainSync(() -> {
            assertEquals(1, avatars.getChildCount());
            avatars.getChildAt(0).performClick();
        });
        clickText("Allow control");
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            JSONObject state = request("GET", path + "/state", token, null);
            if (state.getJSONArray("participants").getJSONObject(0).getBoolean("allowed")) break;
            Thread.sleep(100);
        }
        Thread.sleep(1000);
        JSONObject oldFrame = waitForFrame(path, token);
        request("POST", path + "/pointer", token, pointer(oldFrame).put("frameSequence", oldFrame.getLong("sequence") - 1));
        Thread.sleep(1000);
        assertEquals("Stale frame must not receive a tap", "0", js(web, "window.taps||0"));
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while ("0".equals(js(web, "window.taps||0")) && System.nanoTime() < deadline) {
            request("POST", path + "/pointer", token, pointer(waitForFrame(path, token)));
            Thread.sleep(950);
        }
        assertEquals("Explicitly allowed viewer must tap WebView", "1", js(web, "window.taps||0"));
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while ("0".equals(js(web, "Math.round(scrollY)")) && System.nanoTime() < deadline) {
            request("POST", path + "/pointer", token, pointer(waitForFrame(path, token)).put("action", "scroll").put("deltaX", 0).put("deltaY", 300));
            Thread.sleep(1000);
        }
        assertFalse("Allowed viewer must scroll", "0".equals(js(web, "Math.round(scrollY)")));
        getInstrumentation().runOnMainSync(() -> web.requestFocus());
        js(web, "document.querySelector('#ordinary').focus()");
        Thread.sleep(1200);
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while ("\"\"".equals(js(web, "document.querySelector('#ordinary').value")) && System.nanoTime() < deadline) {
            request("POST", path + "/pointer", token, pointer(waitForFrame(path, token)).put("action", "type").put("text", "hello"));
            Thread.sleep(1000);
        }
        assertEquals("Allowed viewer must type in ordinary input", "\"hello\"", js(web, "document.querySelector('#ordinary').value"));
        js(web, "document.querySelector('#password').focus()");
        Thread.sleep(1200);
        request("POST", path + "/pointer", token, pointer(waitForFrame(path, token)).put("action", "type").put("text", "should not appear"));
        Thread.sleep(1500);
        assertEquals("Sensitive input must reject remote text", "\"\"", js(web, "document.querySelector('#password').value"));
        js(web, "document.activeElement.blur();scrollTo(0,0)");
        Thread.sleep(1000);
        getInstrumentation().runOnMainSync(() -> avatars.getChildAt(0).performClick());
        clickText("Revoke control");
        Thread.sleep(1000);
        request("POST", path + "/pointer", token, pointer(waitForFrame(path, token)));
        Thread.sleep(1500);
        assertEquals("Revoked viewer cannot tap WebView", "1", js(web, "window.taps||0"));
        getInstrumentation().runOnMainSync(() -> {
            try { ((android.widget.Button) field(share, "share")).performClick(); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        clickText("Stop sharing");
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        boolean ended = false;
        while (System.nanoTime() < deadline) {
            try { request("GET", path + "/state", token, null); } catch (java.io.IOException expected) { ended = expected.getMessage().contains("404"); if (ended) break; }
            Thread.sleep(100);
        }
        assertTrue("Relay session must end", ended);
        mainCall(share, "start", new Class<?>[]{String.class}, BASE);
        Object secondSession = waitForField(share, "session");
        String secondId = (String) field(secondSession, "id");
        String secondViewer = URI.create((String) field(secondSession, "viewerUrl")).getFragment().substring("token=".length());
        JSONObject second = request("POST", "/v1/sessions/" + secondId + "/join", secondViewer, new JSONObject().put("name", "Background fixture viewer"));
        String secondToken = second.getString("participantToken");
        waitForFrame("/v1/sessions/" + secondId, secondToken);
        getInstrumentation().runOnMainSync(() -> activity.moveTaskToBack(true));
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        ended = false;
        while (System.nanoTime() < deadline) {
            try { request("GET", "/v1/sessions/" + secondId + "/state", secondToken, null); }
            catch (java.io.IOException expected) { ended = expected.getMessage().contains("404"); if (ended) break; }
            Thread.sleep(100);
        }
        assertTrue("Backgrounding must terminate sharing", ended);
    }

    private void clickText(String label) throws Exception {
        for (int i = 0; i < 60; i++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) {
                for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(label)) {
                    if (node.getText() != null && label.equalsIgnoreCase(node.getText().toString())) {
                        android.graphics.Rect bounds = new android.graphics.Rect();
                        node.getBoundsInScreen(bounds);
                        if (bounds.isEmpty()) continue;
                        long time = android.os.SystemClock.uptimeMillis();
                        android.view.MotionEvent down = android.view.MotionEvent.obtain(time, time, android.view.MotionEvent.ACTION_DOWN, bounds.centerX(), bounds.centerY(), 0);
                        android.view.MotionEvent up = android.view.MotionEvent.obtain(time, time, android.view.MotionEvent.ACTION_UP, bounds.centerX(), bounds.centerY(), 0);
                        down.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN); up.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                        try {
                            getInstrumentation().getUiAutomation().injectInputEvent(down, true);
                            getInstrumentation().getUiAutomation().injectInputEvent(up, true);
                        } finally { down.recycle(); up.recycle(); }
                        return;
                    }
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Could not click " + label + " on " + describe(getInstrumentation().getUiAutomation().getRootInActiveWindow()));
    }
    private static String describe(AccessibilityNodeInfo node) {
        if (node == null) return "";
        String value = " " + node.getText() + " " + node.getContentDescription();
        for (int i=0; i<node.getChildCount(); i++) value += describe(node.getChild(i));
        return value;
    }
    private static JSONObject pointer(JSONObject frame) throws Exception { return new JSONObject().put("action", "tap").put("x", .5).put("y", .5).put("frameSequence", frame.getLong("sequence")); }
    private String js(WebView web, String script) throws Exception {
        AtomicReference<String> result = new AtomicReference<>(); CountDownLatch done = new CountDownLatch(1);
        getInstrumentation().runOnMainSync(() -> web.evaluateJavascript(script, value -> { result.set(value); done.countDown(); }));
        assertTrue(done.await(3, TimeUnit.SECONDS)); return result.get();
    }
    private void mainCall(Object target, String method, Class<?>[] types, Object... args) throws Exception {
        Method call = target.getClass().getDeclaredMethod(method, types); call.setAccessible(true);
        getInstrumentation().runOnMainSync(() -> { try { call.invoke(target, args); } catch (Exception e) { throw new RuntimeException(e); } });
    }
    private static Object field(Object target, String name) throws Exception { Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(target); }
    private Object waitForField(Object target, String name) throws Exception {
        for (int i = 0; i < 80; i++) { getInstrumentation().waitForIdleSync(); Object value = field(target, name); if (value != null) return value; Thread.sleep(100); }
        throw new AssertionError("Missing session");
    }
    private static JSONObject waitForFrame(String path, String token) throws Exception {
        for (int i = 0; i < 80; i++) { JSONObject frame = request("GET", path + "/state", token, null).optJSONObject("frame"); if (frame != null) return frame; Thread.sleep(100); }
        throw new AssertionError("Missing frame");
    }
    private static JSONObject request(String method, String path, String token, JSONObject body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) URI.create(BASE + path).toURL().openConnection();
        conn.setRequestMethod(method); conn.setRequestProperty("Authorization", "Bearer " + token); conn.setConnectTimeout(3000); conn.setReadTimeout(3000);
        try {
            if (body != null) { conn.setDoOutput(true); conn.setRequestProperty("Content-Type", "application/json"); try (java.io.OutputStream out = conn.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); } }
            if (conn.getResponseCode() >= 400) throw new java.io.IOException("Relay " + conn.getResponseCode());
            try (java.util.Scanner scan = new java.util.Scanner(conn.getInputStream(), "UTF-8").useDelimiter("\\A")) { return new JSONObject(scan.next()); }
        } finally { conn.disconnect(); }
    }
}
