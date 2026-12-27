package chat.dclaze.tether.browser;

import android.app.Instrumentation;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

public final class AgentPeerInstrumentationTest extends ActivityInstrumentationTestCase2<FixtureActivity> {
    public AgentPeerInstrumentationTest() { super(FixtureActivity.class); }

    public void testDirectPeerAndPerOperationConsent() throws Exception {
        FixtureActivity activity = getActivity();
        Instrumentation instrumentation = getInstrumentation();
        SystemClock.sleep(1000);
        long deadline = System.currentTimeMillis() + 90000;
        instrumentation.runOnMainSync(() -> {
            activity.agent.onBackground();
            assertTrue(activity.agent.requestHostConnection("abcdefghijklmnopqrstuv", deadline));
        });
        assertEquals("state:approval-pending", await(activity.events, "state:approval-pending", 3000));
        assertFalse(exists(instrumentation, "Approve assistant?"));
        instrumentation.runOnMainSync(() -> activity.agent.onForeground());
        click(instrumentation, "Ask each time"); click(instrumentation, "Connect");
        assertEquals("approved", await(activity.events, "approved", 3000));
        String offer = await(activity.events, "offer:", 15000).substring("offer:".length());
        instrumentation.runOnMainSync(() -> activity.acceptOffer(offer));
        String answer = await(activity.remote, "{", 15000);
        instrumentation.runOnMainSync(() -> assertTrue(activity.agent.applyAnswer(answer)));
        assertEquals("open", await(activity.remote, "open", 15000));
        assertEquals("state:connected:direct", await(activity.events, "state:connected:", 15000));

        JSONObject deniedUi = new JSONObject().put("type", "present_openui").put("id", "ui-denied").put("source", "Card() ");
        instrumentation.runOnMainSync(() -> activity.send(deniedUi));
        waitFor(instrumentation, "Agent request");
        assertNull(activity.events.poll(250, TimeUnit.MILLISECONDS));
        click(instrumentation, "Deny");
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);

        JSONObject allowedUi = new JSONObject().put("type", "present_openui").put("id", "ui-allowed").put("source", "Card()");
        instrumentation.runOnMainSync(() -> activity.send(allowedUi));
        click(instrumentation, "Allow once");
        assertEquals("openui:Card()", await(activity.events, "openui:", 5000));
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);

        instrumentation.runOnMainSync(() -> activity.rejectOpenUi = true);
        JSONObject failedUi = new JSONObject().put("type", "present_openui").put("id", "ui-failed").put("source", "Card()");
        instrumentation.runOnMainSync(() -> activity.send(failedUi));
        click(instrumentation, "Allow once");
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);

        JSONObject deniedView = new JSONObject().put("type", "view").put("id", "view-denied");
        instrumentation.runOnMainSync(() -> activity.send(deniedView));
        click(instrumentation, "Deny");
        JSONObject denied = new JSONObject(await(activity.remote, "{", 5000));
        assertFalse(denied.getBoolean("allowed"));
        assertFalse(denied.has("data"));
        SystemClock.sleep(900);

        JSONObject allowedView = new JSONObject().put("type", "view").put("id", "view-allowed");
        instrumentation.runOnMainSync(() -> activity.send(allowedView));
        click(instrumentation, "Allow once");
        JSONObject view = new JSONObject(await(activity.remote, "{", 5000));
        assertTrue(view.getBoolean("allowed"));
        String frame = view.getJSONObject("data").getString("frame");
        assertTrue(view.getJSONObject("data").getString("image").startsWith("data:image/jpeg;base64,"));
        SystemClock.sleep(900);

        JSONObject deniedTap = new JSONObject().put("type", "tap").put("id", "tap-denied").put("frame", frame).put("x", 0.5).put("y", 0.5);
        instrumentation.runOnMainSync(() -> activity.send(deniedTap));
        click(instrumentation, "Deny");
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        instrumentation.runOnMainSync(() -> assertFalse("tapped".equals(activity.browser.getTitle())));
        SystemClock.sleep(900);

        JSONObject allowedTap = new JSONObject().put("type", "tap").put("id", "tap-allowed").put("frame", frame).put("x", 0.5).put("y", 0.5);
        instrumentation.runOnMainSync(() -> activity.send(allowedTap));
        click(instrumentation, "Allow once");
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(500);
        instrumentation.runOnMainSync(() -> assertEquals("tapped", activity.browser.getTitle()));
        instrumentation.runOnMainSync(() -> {
            activity.browser.setWebViewClient(new android.webkit.WebViewClient() {
                @Override public android.webkit.WebResourceResponse shouldInterceptRequest(android.webkit.WebView view, android.webkit.WebResourceRequest request) {
                    if ("https://fixture.invalid/next".equals(request.getUrl().toString())) {
                        return new android.webkit.WebResourceResponse("text/html", "UTF-8", new java.io.ByteArrayInputStream("<html><head><title>navigated</title></head><body>Next</body></html>".getBytes(StandardCharsets.UTF_8)));
                    }
                    return null;
                }
            });
            activity.browser.loadDataWithBaseURL("https://fixture.invalid/", "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'></head><body><div style='height:3000px'>Scrollable fixture</div></body></html>", "text/html", "UTF-8", null);
        });
        SystemClock.sleep(1000);
        JSONObject scrollView = new JSONObject().put("type", "view").put("id", "scroll-view");
        instrumentation.runOnMainSync(() -> activity.send(scrollView));
        click(instrumentation, "Allow once");
        String scrollFrame = new JSONObject(await(activity.remote, "{", 5000)).getJSONObject("data").getString("frame");
        SystemClock.sleep(900);
        JSONObject deniedScroll = new JSONObject().put("type", "scroll").put("id", "scroll-denied").put("frame", scrollFrame).put("direction", "down");
        instrumentation.runOnMainSync(() -> activity.send(deniedScroll));
        click(instrumentation, "Deny");
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        instrumentation.runOnMainSync(() -> assertEquals(0, activity.browser.getScrollY()));
        SystemClock.sleep(900);
        JSONObject allowedScroll = new JSONObject().put("type", "scroll").put("id", "scroll-allowed").put("frame", scrollFrame).put("direction", "down");
        instrumentation.runOnMainSync(() -> activity.send(allowedScroll));
        click(instrumentation, "Allow once");
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        instrumentation.runOnMainSync(() -> assertTrue(activity.browser.getScrollY() > 0));
        SystemClock.sleep(900);
        JSONObject staleScroll = new JSONObject().put("type", "scroll").put("id", "scroll-stale").put("frame", scrollFrame).put("direction", "down");
        instrumentation.runOnMainSync(() -> activity.send(staleScroll));
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);
        JSONObject invalidNavigation = new JSONObject().put("type", "navigate").put("id", "nav-insecure").put("url", "http://fixture.invalid/next");
        instrumentation.runOnMainSync(() -> activity.send(invalidNavigation));
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);
        JSONObject credentialsNavigation = new JSONObject().put("type", "navigate").put("id", "nav-credentials").put("url", "https://user:pass@fixture.invalid/next");
        instrumentation.runOnMainSync(() -> activity.send(credentialsNavigation));
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);
        JSONObject deniedNavigation = new JSONObject().put("type", "navigate").put("id", "nav-denied").put("url", "https://fixture.invalid/next");
        instrumentation.runOnMainSync(() -> activity.send(deniedNavigation));
        click(instrumentation, "Deny");
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        instrumentation.runOnMainSync(() -> assertFalse("https://fixture.invalid/next".equals(activity.browser.getUrl())));
        SystemClock.sleep(900);
        JSONObject allowedNavigation = new JSONObject().put("type", "navigate").put("id", "nav-allowed").put("url", "https://fixture.invalid/next");
        instrumentation.runOnMainSync(() -> activity.send(allowedNavigation));
        click(instrumentation, "Allow once");
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(500);
        instrumentation.runOnMainSync(() -> assertEquals("navigated", activity.browser.getTitle()));
        instrumentation.runOnMainSync(() -> activity.browser.loadDataWithBaseURL("https://fixture.invalid/", "<html><body><input id='query' type='text'><form onsubmit=\"document.title='submitted';return false\"><input id='search' type='search'></form><input id='password' type='password'><input id='otp' type='text' autocomplete='one-time-code'></body></html>", "text/html", "UTF-8", null));
        SystemClock.sleep(1000);
        instrumentation.runOnMainSync(() -> { activity.browser.requestFocus(); activity.browser.evaluateJavascript("document.getElementById('query').focus()", null); });
        SystemClock.sleep(500);
        JSONObject textView = new JSONObject().put("type", "view").put("id", "text-view");
        instrumentation.runOnMainSync(() -> activity.send(textView));
        click(instrumentation, "Allow once");
        String textFrame = new JSONObject(await(activity.remote, "{", 5000)).getJSONObject("data").getString("frame");
        SystemClock.sleep(900);
        JSONObject invalidText = new JSONObject().put("type", "type_text").put("id", "text-invalid").put("frame", textFrame).put("text", "hello\nsubmit");
        instrumentation.runOnMainSync(() -> activity.send(invalidText));
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);
        JSONObject deniedText = new JSONObject().put("type", "type_text").put("id", "text-denied").put("frame", textFrame).put("text", "hello");
        instrumentation.runOnMainSync(() -> activity.send(deniedText));
        click(instrumentation, "Deny");
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        assertEquals("\"\"", evaluate(instrumentation, activity.browser, "document.getElementById('query').value"));
        SystemClock.sleep(900);
        JSONObject allowedText = new JSONObject().put("type", "type_text").put("id", "text-allowed").put("frame", textFrame).put("text", "hello");
        instrumentation.runOnMainSync(() -> activity.send(allowedText));
        click(instrumentation, "Allow once");
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        assertEquals("\"hello\"", evaluate(instrumentation, activity.browser, "document.getElementById('query').value"));
        SystemClock.sleep(900);
        JSONObject staleText = new JSONObject().put("type", "type_text").put("id", "text-stale").put("frame", textFrame).put("text", "again");
        instrumentation.runOnMainSync(() -> activity.send(staleText));
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        instrumentation.runOnMainSync(() -> { activity.browser.requestFocus(); activity.browser.evaluateJavascript("document.getElementById('search').focus()", null); });
        SystemClock.sleep(900);
        JSONObject searchView = new JSONObject().put("type", "view").put("id", "search-view");
        instrumentation.runOnMainSync(() -> activity.send(searchView));
        click(instrumentation, "Allow once");
        String searchFrame = new JSONObject(await(activity.remote, "{", 5000)).getJSONObject("data").getString("frame");
        SystemClock.sleep(900);
        JSONObject searchText = new JSONObject().put("type", "type_text").put("id", "text-search").put("frame", searchFrame).put("text", "search term");
        instrumentation.runOnMainSync(() -> activity.send(searchText));
        click(instrumentation, "Allow once");
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        assertEquals("\"search term\"", evaluate(instrumentation, activity.browser, "document.getElementById('search').value"));
        SystemClock.sleep(900);
        JSONObject keyView = new JSONObject().put("type", "view").put("id", "key-view");
        instrumentation.runOnMainSync(() -> activity.send(keyView));
        click(instrumentation, "Allow once");
        String keyFrame = new JSONObject(await(activity.remote, "{", 5000)).getJSONObject("data").getString("frame");
        SystemClock.sleep(900);
        JSONObject invalidKey = new JSONObject().put("type", "key").put("id", "key-invalid").put("frame", keyFrame).put("key", "Tab");
        instrumentation.runOnMainSync(() -> activity.send(invalidKey));
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        SystemClock.sleep(900);
        JSONObject deniedKey = new JSONObject().put("type", "key").put("id", "key-denied").put("frame", keyFrame).put("key", "Backspace");
        instrumentation.runOnMainSync(() -> activity.send(deniedKey));
        click(instrumentation, "Deny");
        assertFalse(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        assertEquals("\"search term\"", evaluate(instrumentation, activity.browser, "document.getElementById('search').value"));
        SystemClock.sleep(900);
        JSONObject allowedKey = new JSONObject().put("type", "key").put("id", "key-backspace").put("frame", keyFrame).put("key", "Backspace");
        instrumentation.runOnMainSync(() -> activity.send(allowedKey));
        click(instrumentation, "Allow once");
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        assertEquals("\"search ter\"", evaluate(instrumentation, activity.browser, "document.getElementById('search').value"));
        SystemClock.sleep(900);
        JSONObject enterView = new JSONObject().put("type", "view").put("id", "enter-view");
        instrumentation.runOnMainSync(() -> activity.send(enterView));
        click(instrumentation, "Allow once");
        String enterFrame = new JSONObject(await(activity.remote, "{", 5000)).getJSONObject("data").getString("frame");
        SystemClock.sleep(900);
        JSONObject enterKey = new JSONObject().put("type", "key").put("id", "key-enter").put("frame", enterFrame).put("key", "Enter");
        instrumentation.runOnMainSync(() -> activity.send(enterKey));
        click(instrumentation, "Allow once");
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        for (int attempt = 0; attempt < 30 && !evaluate(instrumentation, activity.browser, "document.title").contains("submitted"); attempt++) SystemClock.sleep(100);
        assertEquals("\"submitted\"", evaluate(instrumentation, activity.browser, "document.title"));
        for (String field : new String[]{"password", "otp"}) {
            instrumentation.runOnMainSync(() -> { activity.browser.requestFocus(); activity.browser.evaluateJavascript("document.getElementById('" + field + "').focus()", null); });
            SystemClock.sleep(900);
            JSONObject sensitiveView = new JSONObject().put("type", "view").put("id", "view-" + field);
            instrumentation.runOnMainSync(() -> activity.send(sensitiveView));
            click(instrumentation, "Allow once");
            String sensitiveFrame = new JSONObject(await(activity.remote, "{", 5000)).getJSONObject("data").getString("frame");
            SystemClock.sleep(900);
            JSONObject sensitiveText = new JSONObject().put("type", "type_text").put("id", "text-" + field).put("frame", sensitiveFrame).put("text", "blocked");
            instrumentation.runOnMainSync(() -> activity.send(sensitiveText));
            click(instrumentation, "Allow once");
            assertFalse("Sensitive field must reject entry", new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
            assertEquals("\"\"", evaluate(instrumentation, activity.browser, "document.getElementById('" + field + "').value"));
            SystemClock.sleep(900);
            JSONObject sensitiveKey = new JSONObject().put("type", "key").put("id", "key-" + field).put("frame", sensitiveFrame).put("key", "Enter");
            instrumentation.runOnMainSync(() -> activity.send(sensitiveKey));
            click(instrumentation, "Allow once");
            assertFalse("Sensitive field must reject keys", new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        }
        instrumentation.runOnMainSync(() -> activity.agent.onBackground());
        assertEquals("state:stopped", await(activity.events, "state:stopped", 5000));
    }

    public void testConnectedAgentOutlivesInvitation() throws Exception {
        FixtureActivity activity = getActivity();
        Instrumentation instrumentation = getInstrumentation();
        SystemClock.sleep(1000);
        long deadline = System.currentTimeMillis() + 8000;
        instrumentation.runOnMainSync(() -> assertTrue(activity.agent.requestHostConnection("abcdefghijklmnopqrstuv", deadline)));
        click(instrumentation, "Ask each time"); click(instrumentation, "Connect");
        String offer = await(activity.events, "offer:", 6000).substring("offer:".length());
        instrumentation.runOnMainSync(() -> activity.acceptOffer(offer));
        String answer = await(activity.remote, "{", 6000);
        instrumentation.runOnMainSync(() -> assertTrue(activity.agent.applyAnswer(answer)));
        assertEquals("open", await(activity.remote, "open", 6000));
        assertEquals("state:connected:direct", await(activity.events, "state:connected:", 6000));
        SystemClock.sleep(Math.max(0, deadline - System.currentTimeMillis()) + 500);
        instrumentation.runOnMainSync(() -> assertTrue(activity.agent.sendSuggestion("Please continue")));
        JSONObject suggestion = new JSONObject(await(activity.remote, "{", 5000));
        assertEquals("suggestion", suggestion.getString("type"));
        assertEquals("Please continue", suggestion.getString("text"));
        JSONObject request = new JSONObject().put("type", "present_openui").put("id", "after-expiry").put("source", "Card()");
        instrumentation.runOnMainSync(() -> activity.send(request));
        click(instrumentation, "Allow once");
        assertEquals("openui:Card()", await(activity.events, "openui:", 5000));
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
    }

    public void testRendezvousRoomAndForegroundApproval() throws Exception {
        FixtureActivity activity = getActivity();
        Instrumentation instrumentation = getInstrumentation();
        SystemClock.sleep(1000);
        instrumentation.runOnMainSync(() -> assertTrue(activity.rendezvous.start("https://localhost:28765/teststage")));
        assertEquals("rv:ready", await(activity.events, "rv:ready", 10000));
        instrumentation.runOnMainSync(() -> assertTrue(activity.rendezvous.copyInvite()));
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        JSONObject invitation = new JSONObject(clipboard.getPrimaryClip().getItemAt(0).coerceToText(activity).toString());
        String origin = invitation.getString("origin"), id = invitation.getString("id"), key = invitation.getString("key");
        long expires = invitation.getLong("expiresAt");
        assertEquals("https://localhost:28765/teststage", origin);
        instrumentation.runOnMainSync(() -> activity.rendezvous.onBackground());
        JSONObject joined = call(origin, "POST", "/v1/rooms/" + id + "/join", invitation.getString("inviteToken"), new JSONObject());
        String peerToken = joined.getString("peerToken");
        assertEquals("rv:approval-pending", await(activity.events, "rv:approval-pending", 10000));
        assertFalse(exists(instrumentation, "Approve assistant?"));
        assertEquals(0, call(origin, "GET", "/v1/rooms/" + id + "/state?after=0", peerToken, null).getJSONArray("messages").length());
        instrumentation.runOnMainSync(() -> activity.rendezvous.onForeground());
        click(instrumentation, "Ask each time"); click(instrumentation, "Connect");
        JSONObject message = null;
        long until = SystemClock.elapsedRealtime() + 20000;
        while (SystemClock.elapsedRealtime() < until && message == null) {
            JSONObject state = call(origin, "GET", "/v1/rooms/" + id + "/state?after=0", peerToken, null);
            if (state.getJSONArray("messages").length() > 0) message = state.getJSONArray("messages").getJSONObject(0);
            else SystemClock.sleep(500);
        }
        assertNotNull(message);
        String offer = AgentSignalCrypto.open(key, id, expires, "offer", message.getString("iv"), message.getString("ciphertext"));
        instrumentation.runOnMainSync(() -> activity.acceptOffer(offer));
        String answer = await(activity.remote, "{", 15000);
        AgentSignalCrypto.Sealed sealed = AgentSignalCrypto.seal(key, id, expires, "answer", answer);
        call(origin, "POST", "/v1/rooms/" + id + "/messages", peerToken, new JSONObject().put("type", "answer").put("iv", sealed.iv).put("ciphertext", sealed.ciphertext));
        assertEquals("open", await(activity.remote, "open", 15000));
        assertEquals("rv:connected:direct", await(activity.events, "rv:connected:", 15000));
        SystemClock.sleep(900);
        JSONObject request = new JSONObject().put("type", "present_openui").put("id", "rendezvous-ui").put("source", "Card()");
        instrumentation.runOnMainSync(() -> activity.send(request));
        click(instrumentation, "Allow once");
        assertEquals("rv-openui:Card()", await(activity.events, "rv-openui:", 5000));
        assertTrue(new JSONObject(await(activity.remote, "{", 5000)).getBoolean("allowed"));
        instrumentation.runOnMainSync(() -> activity.rendezvous.onBackground());
        assertEquals("rv:stopped", await(activity.events, "rv:stopped", 5000));
    }

    public void testStunDisclosureAndCandidateDiscovery() throws Exception {
        FixtureActivity activity = getActivity();
        Instrumentation instrumentation = getInstrumentation();
        SystemClock.sleep(1000);
        long deadline = System.currentTimeMillis() + 60000;
        instrumentation.runOnMainSync(() -> {
            assertFalse(activity.agent.requestHostConnection("abcdefghijklmnopqrstuv", deadline, "turn:10.0.2.2:34789"));
            assertTrue(activity.agent.requestHostConnection("abcdefghijklmnopqrstuv", deadline, "stun:10.0.2.2:34789"));
        });
        waitFor(instrumentation, "STUN service can see your public IP address");
        click(instrumentation, "Ask each time"); click(instrumentation, "Connect");
        String offer = await(activity.events, "offer:", 25000).substring("offer:".length());
        assertTrue(new JSONObject(offer).getString("sdp").contains(" typ srflx"));
        instrumentation.runOnMainSync(() -> activity.agent.stop());
    }

    private static String evaluate(Instrumentation instrumentation, android.webkit.WebView web, String script) throws Exception {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> result = new java.util.concurrent.atomic.AtomicReference<>();
        instrumentation.runOnMainSync(() -> web.evaluateJavascript(script, value -> { result.set(value); done.countDown(); }));
        assertTrue(done.await(5, TimeUnit.SECONDS));
        return result.get();
    }

    private static JSONObject call(String origin, String method, String path, String token, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(origin + path).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(5000); connection.setReadTimeout(5000);
        if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream output = connection.getOutputStream()) { output.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
        }
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream result = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) != -1) result.write(buffer, 0, count);
            return new JSONObject(result.toString("UTF-8"));
        } finally { connection.disconnect(); }
    }

    private static String await(BlockingQueue<String> queue, String prefix, long timeout) throws Exception {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < end) {
            String item = queue.poll(200, TimeUnit.MILLISECONDS);
            if (item != null && item.startsWith(prefix)) return item;
        }
        throw new AssertionError("Missing event " + prefix);
    }

    private static boolean exists(Instrumentation instrumentation, String text) {
        AccessibilityNodeInfo root = instrumentation.getUiAutomation().getRootInActiveWindow();
        if (root == null) return false;
        return !root.findAccessibilityNodeInfosByText(text).isEmpty();
    }

    private static void waitFor(Instrumentation instrumentation, String text) {
        long end = SystemClock.elapsedRealtime() + 8000;
        while (SystemClock.elapsedRealtime() < end) {
            if (exists(instrumentation, text)) return;
            SystemClock.sleep(100);
        }
        throw new AssertionError("Missing dialog " + text);
    }

    private static void click(Instrumentation instrumentation, String text) {
        waitFor(instrumentation, text);
        AccessibilityNodeInfo root = instrumentation.getUiAutomation().getRootInActiveWindow();
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(text);
        for (AccessibilityNodeInfo node : nodes) if (node.getText() != null && text.equalsIgnoreCase(node.getText().toString()) && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
        throw new AssertionError("Cannot click " + text);
    }
}
