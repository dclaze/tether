package chat.dclaze.tether.browser;

import android.app.Instrumentation;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ClipDescription;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import org.json.JSONObject;

@SuppressWarnings("deprecation")
public final class AgentConnectionEndToEndTest extends ActivityInstrumentationTestCase2<MainActivity> {
    private static final String ORIGIN = "https://localhost:28765/teststage";
    private final BlockingQueue<String> remote = new LinkedBlockingQueue<>();

    public AgentConnectionEndToEndTest() { super(MainActivity.class); }

    public void testCopiedInvitationSurvivesHome() throws Exception {
        verifyCopiedInvitationAfterLeaving(false);
    }

    public void testCopiedInvitationSurvivesActivityDestruction() throws Exception {
        verifyCopiedInvitationAfterLeaving(true);
    }

    private JSONObject copiedInvitation(ClipboardManager clipboard) throws Exception {
        String copied = clipboard.getPrimaryClip().getItemAt(0).getText().toString();
        String prefix = AgentRendezvous.INVITATION_PROMPT + "\n\n";
        assertTrue("Clipboard includes connection prompt", copied.startsWith(prefix));
        assertTrue("Clipboard includes owner approval reminder", copied.contains("Wait for my approval in Tether"));
        assertTrue("Clipboard includes privacy reminder", copied.contains("Keep this invitation private"));
        JSONObject invitation = new JSONObject(copied.substring(prefix.length()));
        assertEquals(5, invitation.length());
        assertTrue("Invitation is still time-limited", invitation.getLong("expiresAt") > System.currentTimeMillis());
        return invitation;
    }

    public void testBackClosesWithReceipt() throws Exception {
        assertTrue("Fixture diagnostics enabled", BuildConfig.TEMPORARY_PAIRING_DIAGNOSTICS);
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        Context app = getInstrumentation().getTargetContext();
        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
        try {
            trustFixtureCertificate();
            app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
            MainActivity activity = getActivity();
            getInstrumentation().runOnMainSync(clipboard::clearPrimaryClip);
            click("+ Add agent");
            awaitVisible("Invite assistant");
            click("Copy invitation");
            awaitVisible("Waiting for agent");
            JSONObject invite = copiedInvitation(clipboard);
            String room = invite.getString("id"), inviteToken = invite.getString("inviteToken");
            long remaining = invite.getLong("expiresAt") - System.currentTimeMillis();
            assertTrue("New assistant invitation is approximately ten minutes", remaining > 590_000 && remaining <= 605_000);
            Field agentField = MainActivity.class.getDeclaredField("agent"); agentField.setAccessible(true);
            AgentRendezvous agent = (AgentRendezvous) agentField.get(activity);
            Field hostField = AgentRendezvous.class.getDeclaredField("hostToken"); hostField.setAccessible(true);
            String hostToken = (String) hostField.get(agent);
            assertNotNull(hostToken);
            getInstrumentation().getUiAutomation().performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
            getInstrumentation().waitForIdleSync();
            String peerToken = call("POST", "/v1/rooms/" + room + "/join", inviteToken, new JSONObject()).getString("peerToken");
            JSONObject pending = call("GET", "/v1/rooms/" + room + "/state?after=0", peerToken, null);
            assertFalse("No action approved before owner consent", pending.getBoolean("approved"));
            assertEquals(0, pending.getJSONArray("messages").length());
            java.util.concurrent.atomic.AtomicBoolean backgroundAlert = new java.util.concurrent.atomic.AtomicBoolean();
            for (int attempt = 0; attempt < 100 && !backgroundAlert.get(); attempt++) {
                getInstrumentation().runOnMainSync(() -> backgroundAlert.set(agent.pendingNeedsBackgroundAlert()));
                if (!backgroundAlert.get()) SystemClock.sleep(100);
            }
            assertTrue("Phone detects the pending request in the background", backgroundAlert.get());
            app.startActivity(new android.content.Intent(app, MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
            awaitVisible("Approve assistant?");
            getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
            JSONObject receipt = null;
            for (int attempt = 0; attempt < 50; attempt++) {
                JSONObject state = call("GET", "/v1/rooms/" + room + "/state?after=0", peerToken, null);
                if (state.has("closeReason")) { receipt = state; break; }
                SystemClock.sleep(300);
            }
            assertNotNull("Joined peer receives a closure receipt", receipt);
            assertEquals("cancelled", receipt.getString("closeReason"));
            assertFalse(receipt.getBoolean("approved"));
            assertEquals(0, receipt.getJSONArray("messages").length());
            assertForbidden("GET", "/v1/rooms/" + room + "/state?after=0", hostToken);
            assertForbidden("POST", "/v1/rooms/" + room + "/join", inviteToken);
        } finally { HttpsURLConnection.setDefaultSSLSocketFactory(previous); }
    }

    private void assertForbidden(String method, String path, String token) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(ORIGIN + path).openConnection();
        try {
            connection.setRequestMethod(method); connection.setConnectTimeout(5000); connection.setReadTimeout(5000);
            connection.setRequestProperty("Authorization", "Bearer " + token);
            if ("POST".equals(method)) {
                connection.setRequestProperty("Content-Type", "application/json"); connection.setDoOutput(true);
                try (java.io.OutputStream output = connection.getOutputStream()) { output.write("{}".getBytes("UTF-8")); }
            }
            assertEquals("Closed invitation capability rejected", 403, connection.getResponseCode());
        } finally { connection.disconnect(); }
    }

    private void verifyCopiedInvitationAfterLeaving(boolean destroy) throws Exception {
        assertEquals(ORIGIN, BuildConfig.AGENT_SIGNALING_ORIGIN);
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        Instrumentation instrumentation = getInstrumentation();
        Context app = instrumentation.getTargetContext();
        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
        try {
            trustFixtureCertificate();
            app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
            MainActivity activity = getActivity();
            instrumentation.runOnMainSync(() -> {
                clipboard.clearPrimaryClip();
                Button button = findButton(activity.getWindow().getDecorView(), "+ Add agent");
                assertNotNull(button);
                assertTrue(button.performClick());
            });
            awaitVisible("Invite assistant");
            awaitContains("Copy this invitation to a trusted chat. Approve here.");
            if (!destroy) capture("invite-ready");
            click("Copy invitation");
            for (int attempt = 0; attempt < 50 && !clipboard.hasPrimaryClip(); attempt++) SystemClock.sleep(100);
            assertTrue("Invitation was copied", clipboard.hasPrimaryClip());
            assertTrue("Clipboard marked sensitive", clipboard.getPrimaryClipDescription().getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE));
            JSONObject pasted = copiedInvitation(clipboard);
            long remaining = pasted.getLong("expiresAt") - System.currentTimeMillis();
            assertTrue("New assistant invitation is approximately ten minutes", remaining > 590_000 && remaining <= 605_000);
            awaitVisible("Waiting for agent");
            awaitVisible("Cancel and start over");
            Field expiryLabel = MainActivity.class.getDeclaredField("invitationExpiry");
            expiryLabel.setAccessible(true);
            android.widget.TextView expiryText = (android.widget.TextView) expiryLabel.get(activity);
            assertTrue(expiryText.getText().toString().startsWith("Expires at "));
            if (!destroy) capture("waiting");

            instrumentation.getUiAutomation().performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
            instrumentation.waitForIdleSync();
            SystemClock.sleep(1200);
            if (destroy) {
                instrumentation.runOnMainSync(activity::finish);
                for (int attempt = 0; attempt < 50 && !activity.isDestroyed(); attempt++) SystemClock.sleep(100);
                assertTrue("Activity destroyed while copied invite is pending", activity.isDestroyed());
                SystemClock.sleep(1000);
            }
            String room = pasted.getString("id");
            String peerToken;
            try {
                peerToken = call("POST", "/v1/rooms/" + room + "/join", pasted.getString("inviteToken"), new JSONObject()).getString("peerToken");
            } catch (java.io.IOException failure) {
                fail("Copied invitation room could not be joined after leaving Tether");
                return;
            }
            SystemClock.sleep(3000);
            JSONObject waiting = call("GET", "/v1/rooms/" + room + "/state?after=0", peerToken, null);
            assertTrue(waiting.getBoolean("joined"));
            assertFalse("Waiting room must remain unapproved", waiting.getBoolean("approved"));
            assertEquals("No offer before visible owner approval", 0, waiting.getJSONArray("messages").length());
            android.content.Intent launch = new android.content.Intent(app, MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (destroy) setActivity((MainActivity) instrumentation.startActivitySync(launch));
            else app.startActivity(launch);
            awaitVisible("Approve assistant?");
            if (!destroy) {
                capture("approval-dialog");
                // Simulate the system removing the modal window without an owner decision.
                // The pending review must still be accessible directly from the home action.
                dismissPendingWindow(activity);
                awaitVisible("Review connection");
                capture("approval-pending");
                assertFalse(call("GET", "/v1/rooms/" + room + "/state?after=0", peerToken, null).getBoolean("approved"));
                instrumentation.waitForIdleSync();
                SystemClock.sleep(500);
                click("Review connection");
                awaitVisible("Approve assistant?");
            }
            // Accessibility exposes a newly opened dialog before its entrance animation
            // accepts pointer input. Settle the window before the single consent tap.
            instrumentation.waitForIdleSync();
            SystemClock.sleep(500);
            click("Connect");
            boolean offered = false;
            boolean brokerApproved = false;
            for (int attempt = 0; attempt < 45; attempt++) {
                JSONObject state = call("GET", "/v1/rooms/" + room + "/state?after=0", peerToken, null);
                brokerApproved |= state.getBoolean("approved");
                if (state.getJSONArray("messages").length() > 0) {
                    assertTrue("Offer requires broker approval", state.getBoolean("approved"));
                    offered = true; break;
                }
                SystemClock.sleep(500);
            }
            assertTrue("Owner approval reaches broker", brokerApproved);
            assertTrue("Visible owner approval enables the signaling offer", offered);
            awaitVisible("Connecting assistant…");
            if (!destroy) capture("connecting");
            click("Connecting assistant…");
            click("Disconnect");
            awaitVisible("Connection closed.");
            if (!destroy) capture("closed");
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
        }
    }

    public void testExpiredInvitationCanRetry() throws Exception {
        assertEquals(ORIGIN, BuildConfig.AGENT_SIGNALING_ORIGIN);
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        Instrumentation instrumentation = getInstrumentation();
        Context app = instrumentation.getTargetContext();
        try {
            trustFixtureCertificate();
            app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
            MainActivity activity = getActivity();
            click("+ Add agent");
            awaitVisible("Invite assistant");
            click("Copy invitation");
            awaitVisible("Waiting for agent");
            Field agentField = MainActivity.class.getDeclaredField("agent");
            agentField.setAccessible(true);
            AgentRendezvous connection = (AgentRendezvous) agentField.get(activity);
            Field expiryField = AgentRendezvous.class.getDeclaredField("expires");
            expiryField.setAccessible(true);
            Field generationField = AgentRendezvous.class.getDeclaredField("generation");
            generationField.setAccessible(true);
            java.lang.reflect.Method poll = AgentRendezvous.class.getDeclaredMethod("poll", long.class);
            poll.setAccessible(true);
            // Deterministically exercise the local room deadline while the Activity is detached.
            // The broker is still an actual isolated fixture and the expiry clock is synthetic.
            instrumentation.getUiAutomation().performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
            instrumentation.waitForIdleSync();
            SystemClock.sleep(600);
            instrumentation.runOnMainSync(() -> {
                try {
                    expiryField.setLong(connection, System.currentTimeMillis() - BrokerDeadline.SKEW_GRACE_MS - 1);
                    poll.invoke(connection, generationField.getLong(connection));
                } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            });
            app.startActivity(new android.content.Intent(app, MainActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
            awaitVisible("Invitation expired. Add agent to try again.");
            awaitVisible("+ Add agent");
            capture("expired");
            click("+ Add agent");
            awaitVisible("Invite assistant");
            click("Copy invitation");
            awaitVisible("Waiting for agent");
            click("Cancel and start over");
            awaitVisible("Connection closed.");
        } finally { HttpsURLConnection.setDefaultSSLSocketFactory(previous); }
    }

    public void testConnectionChoice() throws Exception {
        Instrumentation instrumentation = getInstrumentation();
        Context app = instrumentation.getTargetContext();
        assertTrue(app.getPackageName().endsWith(".sharetest"));
        android.content.SharedPreferences prefs = app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE);
        prefs.edit().remove("agentAskEachTime").putBoolean("joltPromptShown", true)
            .putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
        MainActivity activity = getActivity();
        class Owner implements AgentPeer.Listener {
            int approvals, grants, setups;
            boolean offered, ready;
            public void onAnswer(String answer) {}
            public void onState(String state) {}
            public boolean onOpenUi(String source) { return false; }
            public void onHostApproved() { approvals++; }
            public boolean durablePairOffered() { return offered; }
            public boolean durablePairAvailable() { return ready; }
            public void requestPairingPermissions() { setups++; }
            public boolean prepareBackgroundRestore() { return ready; }
            public boolean onDurableGrant() { grants++; return true; }
        }
        Owner owner = new Owner();
        AgentPeer peer = new AgentPeer(app, owner);
        AtomicReference<WebView> browser = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            browser.set(new WebView(activity));
            peer.attach(activity, browser.get());
            peer.onForeground();
        });
        Field field = AgentPeer.class.getDeclaredField("dialog");
        field.setAccessible(true);
        class Prompt {
            View decor;
            android.app.AlertDialog dialog;
            void open(boolean checked) throws Exception {
                int approvals = owner.approvals;
                instrumentation.runOnMainSync(() -> assertTrue(peer.requestHostConnection("A".repeat(22),
                    System.currentTimeMillis() + 120000, BuildConfig.AGENT_STUN_SERVER)));
                inspect(checked);
                assertEquals(approvals, owner.approvals);
            }
            void inspect(boolean checked) throws Exception {
                instrumentation.waitForIdleSync();
                dialog = (android.app.AlertDialog) field.get(peer);
                assertTrue(dialog.isShowing());
                decor = dialog.getWindow().getDecorView();
                assertEquals(checked, ((android.widget.CheckBox) findButton(decor, "Ask each time")).isChecked());
            }
            void tap(String label) {
                instrumentation.runOnMainSync(() -> {
                    Button button = findButton(decor, label);
                    assertTrue(button.isShown() && button.isEnabled());
                    button.performClick();
                });
                instrumentation.waitForIdleSync();
            }
            void connect(boolean checked) {
                int approvals = owner.approvals;
                tap("Connect");
                assertEquals(approvals + 1, owner.approvals);
                assertEquals(checked, prefs.getBoolean("agentAskEachTime", !checked));
                instrumentation.runOnMainSync(peer::stop);
            }
        }
        Prompt prompt = new Prompt();
        try {
            prompt.open(true);
            SystemClock.sleep(400);
            try (java.io.FileOutputStream file = activity.openFileOutput("connection-choice.png", 0)) {
                instrumentation.getUiAutomation().takeScreenshot().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, file);
            }
            prompt.tap("Ask each time");
            prompt.tap("Deny");
            assertFalse(prefs.contains("agentAskEachTime"));
            assertEquals(0, owner.approvals);

            prompt.open(true);
            prompt.tap("Ask each time");
            assertFalse(prefs.contains("agentAskEachTime"));
            prompt.connect(false);

            owner.offered = true;
            prompt.open(false);
            prompt.tap("Ask each time");
            prompt.tap("Deny");
            assertFalse(prefs.getBoolean("agentAskEachTime", true));
            assertEquals(1, owner.approvals);

            prompt.open(false);
            prompt.tap("Set up background Jolt");
            assertEquals(1, owner.setups);
            owner.ready = true;
            instrumentation.runOnMainSync(peer::finishPairingSetup);
            prompt.inspect(false);
            assertEquals(1, owner.approvals);
            String persist = "Keep this pairing until I revoke it";
            assertFalse(((android.widget.CheckBox) findButton(prompt.decor, persist)).isChecked());
            prompt.tap(persist);
            prompt.connect(false);
            assertEquals(1, owner.grants);

            prompt.open(false);
            assertFalse(((android.widget.CheckBox) findButton(prompt.decor, persist)).isChecked());
            prompt.tap("Ask each time");
            prompt.connect(true);
            assertEquals(1, owner.grants);
            prompt.open(true);
            prompt.tap("Deny");
            assertEquals(3, owner.approvals);
        } finally {
            instrumentation.runOnMainSync(() -> { peer.close(); browser.get().destroy(); });
            prefs.edit().remove("agentAskEachTime").commit();
        }
    }

    public void testHarnessConsentDeny() throws Exception {
        assertEquals(ORIGIN, BuildConfig.AGENT_SIGNALING_ORIGIN);
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        try {
            trustFixtureCertificate();
            Instrumentation instrumentation = getInstrumentation();
            Context app = instrumentation.getTargetContext();
            app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
            MainActivity activity = getActivity();
            ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
            instrumentation.runOnMainSync(() -> {
                clipboard.clearPrimaryClip();
                Button button = findButton(activity.getWindow().getDecorView(), "+ Add agent");
                assertNotNull(button);
                assertTrue(button.performClick());
            });
            click("Copy invitation");
            for (int attempt = 0; attempt < 50 && !clipboard.hasPrimaryClip(); attempt++) SystemClock.sleep(100);
            JSONObject invitation = copiedInvitation(clipboard);
            String id = invitation.getString("id"), key = invitation.getString("key");
            long expires = invitation.getLong("expiresAt");
            AgentSignalCrypto.Sealed harness = AgentSignalCrypto.seal(key, id, expires, "harness", HarnessConnectionViewTest.fixtureProfile().toString());
            JSONObject metadata = new JSONObject().put("harness", new JSONObject().put("iv", harness.iv).put("ciphertext", harness.ciphertext));
            String peerToken = call("POST", "/v1/rooms/" + id + "/join", invitation.getString("inviteToken"), metadata).getString("peerToken");
            waitForHarness(activity, "Awaiting approval");
            SystemClock.sleep(400);
            captureHarness(activity, "harness-consent");
            View consent = harnessConsentDecor(activity);
            java.util.ArrayList<String> labels = new java.util.ArrayList<>();
            instrumentation.runOnMainSync(() -> gatherLabels(consent, labels));
            int askIndex = labels.indexOf("Ask each time"), grantIndex = labels.indexOf("Grant session");
            assertTrue(askIndex >= 0 && grantIndex == -1);
            assertTrue(labels.contains("Approve each browser action."));
            assertTrue(labels.contains("How access works"));
            if (!BuildConfig.AGENT_STUN_SERVER.isEmpty()) {
                int ipIndex = labels.indexOf("stun:stun.l.google.com:19302".equals(BuildConfig.AGENT_STUN_SERVER) ? "Google sees your IP to connect you." : "The connection service sees your IP.");
                assertTrue(ipIndex >= 0 && ipIndex < askIndex);
            }
            instrumentation.runOnMainSync(() -> {
                android.widget.ScrollView scroll = findConsentScroll(consent);
                assertNotNull(scroll);
                android.widget.CheckBox ask = (android.widget.CheckBox) findButton(consent, "Ask each time");
                assertTrue(ask.isChecked());
                ask.performClick();
                assertFalse(ask.isChecked());
                assertTrue(consent.isShown());
                ask.performClick();
                assertTrue(ask.isChecked());
            });
            SystemClock.sleep(300);
            captureHarness(activity, "harness-consent-bottom");
            click("Deny");
            for (int attempt = 0; attempt < 50; attempt++) {
                try {
                    JSONObject pending = call("GET", "/v1/rooms/" + id + "/state?after=0", peerToken, null);
                    assertFalse(pending.getBoolean("approved"));
                } catch (java.io.FileNotFoundException denied) { return; }
                SystemClock.sleep(100);
            }
            fail("Denied invitation remained available");
        } finally { HttpsURLConnection.setDefaultSSLSocketFactory(previous); }
    }

    public void testAppInvitationApprovalAndOpenUiRoundTrip() throws Exception {
        if (!ORIGIN.equals(BuildConfig.AGENT_SIGNALING_ORIGIN)) return;
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        MainActivity activity = null;
        WebView guest = null;
        try {
            trustFixtureCertificate();
            Context app = getInstrumentation().getTargetContext();
            app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
            activity = getActivity();
            MainActivity target = activity;
            Instrumentation instrumentation = getInstrumentation();
            instrumentation.runOnMainSync(() -> {
                Button button = findButton(target.getWindow().getDecorView(), "+ Add agent");
                assertNotNull(button);
                assertTrue(button.performClick());
            });
            ClipboardManager clipboard = (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
            instrumentation.runOnMainSync(clipboard::clearPrimaryClip);
            awaitVisible("Invite assistant");
            SystemClock.sleep(250);
            click("Copy invitation");
            for (int attempt = 0; attempt < 50 && !clipboard.hasPrimaryClip(); attempt++) SystemClock.sleep(100);
            assertTrue("Invitation was not copied", clipboard.hasPrimaryClip());
            assertTrue(clipboard.getPrimaryClipDescription().getExtras().getBoolean(ClipDescription.EXTRA_IS_SENSITIVE));
            JSONObject invitation = copiedInvitation(clipboard);
            assertEquals(ORIGIN, invitation.getString("origin"));
            String id = invitation.getString("id"), key = invitation.getString("key");
            long expires = invitation.getLong("expiresAt");
            AgentSignalCrypto.Sealed harness = AgentSignalCrypto.seal(key, id, expires, "harness", HarnessConnectionViewTest.fixtureProfile().toString());
            JSONObject metadata = new JSONObject().put("harness", new JSONObject().put("iv", harness.iv).put("ciphertext", harness.ciphertext));
            String peerToken = call("POST", "/v1/rooms/" + id + "/join", invitation.getString("inviteToken"), metadata).getString("peerToken");
            waitForHarness(target, "Awaiting approval");
            awaitVisible("Approve assistant?");
            SystemClock.sleep(500);
            captureHarness(target, "harness-consent");
            click("Connect");
            JSONObject message = null;
            long timeout = SystemClock.elapsedRealtime() + 20000;
            while (SystemClock.elapsedRealtime() < timeout && message == null) {
                JSONObject state = call("GET", "/v1/rooms/" + id + "/state?after=0", peerToken, null);
                if (state.getJSONArray("messages").length() > 0) message = state.getJSONArray("messages").getJSONObject(0);
                else SystemClock.sleep(250);
            }
            assertNotNull("Approved agent must receive an offer", message);
            String offer = AgentSignalCrypto.open(key, id, expires, "offer", message.getString("iv"), message.getString("ciphertext"));
            AtomicReference<WebView> guestRef = new AtomicReference<>();
            instrumentation.runOnMainSync(() -> {
                WebView view = new WebView(target);
                view.getSettings().setJavaScriptEnabled(true);
                view.addJavascriptInterface(new Object() { @JavascriptInterface public void message(String value) { remote.add(value); } }, "fixtureNative");
                view.loadDataWithBaseURL("https://fixture.invalid/", "<html><body>fixture</body></html>", "text/html", "UTF-8", null);
                view.setAlpha(0f);
                target.addContentView(view, new FrameLayout.LayoutParams(1, 1));
                guestRef.set(view);
            });
            guest = guestRef.get();
            SystemClock.sleep(1000);
            WebView remoteWeb = guest;
            String code = "(async()=>{const o=" + offer + ";const p=new RTCPeerConnection({iceServers:[]});window.testPeer=p;p.ondatachannel=e=>{window.testChannel=e.channel;e.channel.onopen=()=>fixtureNative.message('open');e.channel.onmessage=m=>fixtureNative.message(m.data)};await p.setRemoteDescription({type:'offer',sdp:o.sdp});await p.setLocalDescription(await p.createAnswer());if(p.iceGatheringState!=='complete')await new Promise(r=>p.addEventListener('icegatheringstatechange',()=>{if(p.iceGatheringState==='complete')r()}));fixtureNative.message(JSON.stringify({version:1,type:'answer',session:o.session,expires:o.expires,sdp:p.localDescription.sdp}))})().catch(()=>fixtureNative.message('error'))";
            instrumentation.runOnMainSync(() -> remoteWeb.evaluateJavascript(code, null));
            String answer = awaitRemote("{", 15000);
            AgentSignalCrypto.Sealed sealed = AgentSignalCrypto.seal(key, id, expires, "answer", answer);
            call("POST", "/v1/rooms/" + id + "/messages", peerToken, new JSONObject().put("type", "answer").put("iv", sealed.iv).put("ciphertext", sealed.ciphertext));
            assertEquals("open", awaitRemote("open", 15000));
            waitForAgentConnected(target);
            assertTrue(app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).getBoolean("assistantConnectedOnce", false));
            Field welcomeField = MainActivity.class.getDeclaredField("homeWelcome");
            welcomeField.setAccessible(true);
            View welcome = (View) welcomeField.get(target);
            instrumentation.runOnMainSync(() -> assertFalse("Welcome hides after the first verified connection", welcome.isShown()));
            capture("connected");
            waitForHarness(target, "Connected · Direct");
            SystemClock.sleep(1300);
            captureHarness(target, "harness-live-direct");
            Field browserField = MainActivity.class.getDeclaredField("web");
            browserField.setAccessible(true);
            WebView browser = (WebView) browserField.get(target);
            instrumentation.runOnMainSync(() -> browser.loadDataWithBaseURL("https://fixture.invalid/", "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>html,body{height:100%;margin:0}button{width:100%;height:100%}</style></head><body><button onclick=\"document.title='tapped'\">Test control</button></body></html>", "text/html", "UTF-8", null));
            for (int attempt = 0; attempt < 80 && !evaluate(browser, "document.body?.innerText").contains("Test control"); attempt++) SystemClock.sleep(100);
            assertTrue("Fixture page must render", evaluate(browser, "document.body.innerText").contains("Test control"));
            JSONObject viewRequest = new JSONObject().put("type", "view").put("id", "app-view");
            instrumentation.runOnMainSync(() -> remoteWeb.evaluateJavascript("window.testChannel.send(" + JSONObject.quote(viewRequest.toString()) + ")", null));
            click("Allow once");
            JSONObject viewResult = new JSONObject(awaitRemote("{", 10000));
            assertTrue("Browser view must be approved", viewResult.getBoolean("allowed"));
            assertTrue(viewResult.getJSONObject("data").getString("image").startsWith("data:image/jpeg;base64,"));
            assertAgentBubble(target, null);
            SystemClock.sleep(900);
            JSONObject tapRequest = new JSONObject().put("type", "tap").put("id", "app-tap").put("frame", viewResult.getJSONObject("data").getString("frame")).put("x", 0.5).put("y", 0.5);
            instrumentation.runOnMainSync(() -> remoteWeb.evaluateJavascript("window.testChannel.send(" + JSONObject.quote(tapRequest.toString()) + ")", null));
            click("Allow once");
            assertTrue("Browser tap must be approved", new JSONObject(awaitRemote("{", 10000)).getBoolean("allowed"));
            for (int attempt = 0; attempt < 50 && !evaluate(browser, "document.title").contains("tapped"); attempt++) SystemClock.sleep(100);
            assertTrue("Approved tap must activate the page", evaluate(browser, "document.title").contains("tapped"));
            SystemClock.sleep(900);
            JSONObject request = new JSONObject().put("type", "present_openui").put("id", "app-ui")
                .put("source", "root = Card([text, buttons])\ntext = TextContent(\"Review the route\")\nbuttons = Buttons([button])\nbutton = Button(\"Explain\", @ToAssistant(\"Explain the route\"))");
            instrumentation.runOnMainSync(() -> remoteWeb.evaluateJavascript("window.testChannel.send(" + JSONObject.quote(request.toString()) + ")", null));
            click("Deny");
            assertFalse(new JSONObject(awaitRemote("{", 10000)).getBoolean("allowed"));
            assertAgentBubble(target, null);
            SystemClock.sleep(900);
            request.put("id", "app-ui-approved");
            instrumentation.runOnMainSync(() -> remoteWeb.evaluateJavascript("window.testChannel.send(" + JSONObject.quote(request.toString()) + ")", null));
            click("Allow once");
            assertTrue(new JSONObject(awaitRemote("{", 10000)).getBoolean("allowed"));
            assertAgentBubble(target, "Review · Review the route");
            Field field = MainActivity.class.getDeclaredField("interactiveRenderer");
            field.setAccessible(true);
            TetherOpenUI renderer = (TetherOpenUI) field.get(target);
            assertNotNull(renderer);
            AtomicReference<WebView> renderedRef = new AtomicReference<>();
            instrumentation.runOnMainSync(() -> renderedRef.set((WebView) renderer.getView()));
            WebView rendered = renderedRef.get();
            String visible = "";
            for (int attempt = 0; attempt < 80; attempt++) {
                visible = evaluate(rendered, "document.body.innerText");
                if (visible.contains("Review the route") && visible.contains("Explain")) break;
                SystemClock.sleep(100);
            }
            assertTrue("OpenUI must actually render", visible.contains("Review the route") && visible.contains("Explain"));
            String rectangle = evaluate(rendered, "JSON.stringify((()=>{let b=[...document.querySelectorAll('button')].find(v=>v.innerText.trim()==='Explain');b.scrollIntoView({block:'center'});let r=b.getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2,width:window.innerWidth}})())");
            JSONObject bounds = new JSONObject(new org.json.JSONArray("[" + rectangle + "]").getString(0));
            int[] location = new int[2];
            int[] size = new int[2];
            instrumentation.runOnMainSync(() -> { rendered.getLocationOnScreen(location); size[0] = rendered.getWidth(); size[1] = rendered.getHeight(); });
            double scale = size[0] / bounds.getDouble("width");
            float tapX = location[0] + (float) (bounds.getDouble("x") * scale);
            float tapY = location[1] + (float) (bounds.getDouble("y") * scale);
            assertTrue("Button outside WebView: location=" + location[0] + "," + location[1] + " size=" + size[0] + "x" + size[1] + " bounds=" + bounds, tapX >= location[0] && tapX < location[0] + size[0] && tapY >= location[1] && tapY < location[1] + size[1]);
            evaluate(rendered, "window.testLastClick=null;document.addEventListener('click',e=>window.testLastClick={trusted:e.isTrusted,text:e.target.innerText},true);true");
            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, tapX, tapY, 0);
            MotionEvent up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, tapX, tapY, 0);
            instrumentation.sendPointerSync(down); SystemClock.sleep(60); instrumentation.sendPointerSync(up);
            down.recycle(); up.recycle();
            SystemClock.sleep(500);
            String lastClick = evaluate(rendered, "JSON.stringify(window.testLastClick)");
            assertTrue("Expected a trusted button click at " + tapX + "," + tapY + "; location=" + location[0] + "," + location[1] + " size=" + size[0] + "x" + size[1] + " bounds=" + bounds + " observed=" + lastClick, lastClick.contains("Explain") && lastClick.contains("true"));
            click("Send");
            JSONObject suggestion = new JSONObject(awaitRemote("{", 10000));
            assertEquals("suggestion", suggestion.getString("type"));
            assertEquals("Explain the route", suggestion.getString("text"));
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
            WebView view = guest;
            if (view != null) getInstrumentation().runOnMainSync(() -> {
                if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
                view.destroy();
            });
        }
    }

    public void testExternalMcpControlsBrowser() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        Context app = getInstrumentation().getTargetContext();
        java.io.File invite = new java.io.File(app.getFilesDir(), "mcp-fixture-invitation.json");
        java.io.File pending = new java.io.File(app.getFilesDir(), "mcp-fixture-invitation.tmp");
        java.io.File ready = new java.io.File(app.getFilesDir(), "mcp-fixture-ready");
        java.io.File joltReady = new java.io.File(app.getFilesDir(), "mcp-fixture-jolt-ready");
        java.io.File bubbleReady = new java.io.File(app.getFilesDir(), "mcp-fixture-bubble-ready");
        java.io.File navigationReady = new java.io.File(app.getFilesDir(), "mcp-fixture-navigation-ready");
        java.io.File fieldReady = new java.io.File(app.getFilesDir(), "mcp-fixture-field-ready");
        java.io.File cardReady = new java.io.File(app.getFilesDir(), "mcp-fixture-card-ready");
        java.io.File complete = new java.io.File(app.getFilesDir(), "mcp-fixture-complete");
        java.io.File done = new java.io.File(app.getFilesDir(), "mcp-fixture-done");
        invite.delete(); pending.delete(); ready.delete(); joltReady.delete(); bubbleReady.delete(); navigationReady.delete(); fieldReady.delete(); cardReady.delete(); complete.delete(); done.delete();
        try {
            if (ORIGIN.equals(BuildConfig.AGENT_SIGNALING_ORIGIN)) trustFixtureCertificate();
            app.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
            MainActivity activity = getActivity();
            Instrumentation instrumentation = getInstrumentation();
            instrumentation.runOnMainSync(() -> {
                Button button = findButton(activity.getWindow().getDecorView(), "+ Add agent");
                assertNotNull(button);
                assertTrue(button.performClick());
            });
            ClipboardManager clipboard = (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
            instrumentation.runOnMainSync(clipboard::clearPrimaryClip);
            click("Copy invitation");
            for (int attempt = 0; attempt < 50 && !clipboard.hasPrimaryClip(); attempt++) SystemClock.sleep(100);
            assertTrue("Invitation was not copied", clipboard.hasPrimaryClip());
            try (java.io.FileOutputStream output = new java.io.FileOutputStream(pending)) {
                output.write(clipboard.getPrimaryClip().getItemAt(0).getText().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            assertTrue("Invitation must be published atomically", pending.renameTo(invite));
            click("Ask each time"); click("Connect");
            waitForAgentConnected(activity);
            Field browserField = MainActivity.class.getDeclaredField("web");
            browserField.setAccessible(true);
            WebView browser = (WebView) browserField.get(activity);
            instrumentation.runOnMainSync(() -> {
                browser.setWebViewClient(new android.webkit.WebViewClient() {
                    @Override public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, android.webkit.WebResourceRequest request) {
                        if ("https://fixture.invalid/next".equals(request.getUrl().toString())) {
                            return new android.webkit.WebResourceResponse("text/html", "UTF-8", new java.io.ByteArrayInputStream("<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><title>navigated</title><style>html,body,form{height:100%;margin:0}input{width:100%;height:100%}</style></head><body><form onsubmit=\"document.title='submitted';return false\"><input id='query' type='text'></form></body></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                        }
                        return null;
                    }
                });
                browser.loadDataWithBaseURL("https://fixture.invalid/", "<html><head><meta name='viewport' content='width=device-width,initial-scale=1'><style>html,body{height:100%;margin:0}button{width:100%;height:100%}</style></head><body><button onclick=\"document.title='tapped'\">Test control</button><div style='height:3000px'>More content</div></body></html>", "text/html", "UTF-8", null);
            });
            for (int attempt = 0; attempt < 80 && !evaluate(browser, "document.body?.innerText").contains("Test control"); attempt++) SystemClock.sleep(100);
            assertTrue("Fixture page must render", evaluate(browser, "document.body.innerText").contains("Test control"));
            assertTrue(ready.createNewFile());
            Field messageField = MainActivity.class.getDeclaredField("agentMessage"); messageField.setAccessible(true);
            android.widget.TextView message = (android.widget.TextView) messageField.get(activity);
            if (new java.io.File(app.getFilesDir(), "mcp-fixture-trace-mode").exists()) {
                for (int attempt = 0; attempt < 100 && !message.getText().toString().contains("Trace fixture"); attempt++) SystemClock.sleep(100);
                assertTrue("Trace fixture message rendered", message.getText().toString().contains("Trace fixture"));
                assertTrue(new java.io.File(app.getFilesDir(), "mcp-fixture-trace-ack").createNewFile());
                return;
            }
            for (int attempt = 0; attempt < 100 && !message.getText().toString().contains("MCP Jolt fixture"); attempt++) SystemClock.sleep(100);
            assertTrue("Agent-authored Jolt message rendered", message.getText().toString().contains("MCP Jolt fixture"));
            click("Reply");
            setDialogText("My fixture reply");
            click("Send reply");
            instrumentation.getUiAutomation().executeShellCommand("appops set " + app.getPackageName() + " SYSTEM_ALERT_WINDOW allow").close();
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.getUiAutomation().executeShellCommand("pm grant " + app.getPackageName() + " android.permission.POST_NOTIFICATIONS").close();
            click("✓ Connected ›"); click("Jolt settings"); click("Allow restore");
            for (int attempt = 0; attempt < 40 && !activity.getPreferences(Context.MODE_PRIVATE).getBoolean("agentRestoreJolt", false); attempt++) SystemClock.sleep(100);
            assertTrue("Owner restore preference must be enabled", activity.getPreferences(Context.MODE_PRIVATE).getBoolean("agentRestoreJolt", false));
            // Exercise the actual overlay service attachment and owner dismissal lifecycle.
            instrumentation.runOnMainSync(() -> activity.startForegroundService(new android.content.Intent(activity, JoltService.class)));
            waitForFloating(activity, true);
            instrumentation.runOnMainSync(() -> activity.stopService(new android.content.Intent(activity, JoltService.class)));
            waitForFloating(activity, false);
            assertTrue(joltReady.createNewFile());
            waitForFloating(activity, true);
            for (int attempt = 0; attempt < 100 && !message.getText().toString().contains("MCP floating fixture"); attempt++) SystemClock.sleep(100);
            assertTrue("Floating message reached the in-app companion", message.getText().toString().contains("MCP floating fixture"));
            waitForOverlayWindows(app, 2);
            instrumentation.runOnMainSync(() -> {
                Button dismiss = findButton(activity.getWindow().getDecorView(), "Dismiss message");
                assertNotNull(dismiss); assertTrue(dismiss.performClick());
            });
            waitForOverlayWindows(app, 1);
            // Dismissing an Android dialog or overlay is asynchronous; do not
            // request the foreground-only canvas until the activity regains focus.
            java.util.concurrent.atomic.AtomicBoolean hasFocus = new java.util.concurrent.atomic.AtomicBoolean();
            for (int attempt = 0; attempt < 50 && !hasFocus.get(); attempt++) {
                instrumentation.runOnMainSync(() -> hasFocus.set(activity.hasWindowFocus()));
                if (!hasFocus.get()) SystemClock.sleep(100);
            }
            assertTrue("Tether must regain focus before canvas capture", hasFocus.get());
            assertTrue(bubbleReady.createNewFile());
            for (int attempt = 0; attempt < 200 && !evaluate(browser, "document.title").contains("tapped"); attempt++) SystemClock.sleep(100);
            assertTrue("Preapproved MCP tap activates page", evaluate(browser, "document.title").contains("tapped"));
            for (int attempt = 0; attempt < 100; attempt++) {
                if (evaluate(browser, "document.title").contains("navigated")) break;
                SystemClock.sleep(100);
            }
            assertTrue("Preapproved MCP navigation must load target", evaluate(browser, "document.title").contains("navigated"));
            assertTrue(navigationReady.createNewFile());
            assertAgentBubble(activity, "Your agent is opening a page.");
            int stableHeight = -1, stableSamples = 0;
            for (int attempt = 0; attempt < 150 && stableSamples < 10; attempt++) {
                boolean focused = evaluate(browser, "document.activeElement?.id").equals("\"query\"");
                int height = browser.getHeight();
                stableSamples = focused && height == stableHeight ? stableSamples + 1 : 0;
                stableHeight = height;
                SystemClock.sleep(100);
            }
            assertTrue("Focused field and viewport must settle before the next frame", stableSamples >= 10);
            assertTrue(fieldReady.createNewFile());
            for (int attempt = 0; attempt < 100 && !evaluate(browser, "document.getElementById('query')?.value").equals("\"hello tethe\""); attempt++) SystemClock.sleep(100);
            assertEquals("Preapproved text and Backspace reached field", "\"hello tethe\"", evaluate(browser, "document.getElementById('query').value"));
            click("Allow once"); // Enter still needs review.
            for (int attempt = 0; attempt < 50 && !evaluate(browser, "document.title").contains("submitted"); attempt++) SystemClock.sleep(100);
            assertTrue("MCP Enter submits the synthetic form", evaluate(browser, "document.title").contains("submitted"));
            Field rendererField = MainActivity.class.getDeclaredField("interactiveRenderer");
            rendererField.setAccessible(true);
            TetherOpenUI renderer = null;
            for (int attempt = 0; attempt < 50 && renderer == null; attempt++) {
                AtomicReference<TetherOpenUI> current = new AtomicReference<>();
                instrumentation.runOnMainSync(() -> {
                    try { current.set((TetherOpenUI) rendererField.get(activity)); }
                    catch (IllegalAccessException error) { throw new AssertionError(error); }
                });
                renderer = current.get();
                if (renderer == null) SystemClock.sleep(100);
            }
            assertNotNull(renderer);
            TetherOpenUI rendered = renderer;
            AtomicReference<WebView> view = new AtomicReference<>();
            instrumentation.runOnMainSync(() -> view.set((WebView) rendered.getView()));
            for (int attempt = 0; attempt < 80 && !evaluate(view.get(), "document.body?.innerText").contains("MCP fixture"); attempt++) SystemClock.sleep(100);
            assertTrue("MCP OpenUI must render", evaluate(view.get(), "document.body.innerText").contains("MCP fixture"));
            assertAgentBubble(activity, "Review · MCP fixture");
            waitForOverlayWindows(app, 1);
            assertTrue(cardReady.createNewFile());
            WebView decision = null;
            for (int attempt = 0; attempt < 100; attempt++) {
                TetherOpenUI next = (TetherOpenUI) rendererField.get(activity);
                if (next != null && next != renderer) {
                    AtomicReference<WebView> nextView = new AtomicReference<>();
                    instrumentation.runOnMainSync(() -> nextView.set((WebView) next.getView()));
                    if (evaluate(nextView.get(), "document.body?.innerText").contains("Choose fixture")) { decision = nextView.get(); break; }
                }
                SystemClock.sleep(100);
            }
            assertNotNull("Decision card visibly rendered", decision);
            assertAgentBubble(activity, "Choose · Choose fixture");
            assertAgentReplyActions(activity, false);
            waitForOverlayWindows(app, 1);
            for (int attempt = 0; attempt < 100 && !message.getText().toString().contains("Review the options carefully."); attempt++) SystemClock.sleep(100);
            assertAgentBubble(activity, "Review the options carefully.");
            assertAgentReplyActions(activity, true);
            waitForOverlayWindows(app, 1);
            // The added bubble reduces the viewport. Scroll the actual option into view before physical input.
            JSONObject bounds = new JSONObject(evaluate(decision, "(()=>{const b=[...document.querySelectorAll('button')].find(e=>e.innerText==='Option B');if(!b)return {};b.scrollIntoView({block:'center'});const r=b.getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2,width:innerWidth}})()"));
            int[] location = new int[2], size = new int[2]; WebView selected = decision;
            android.graphics.Rect visible = new android.graphics.Rect();
            instrumentation.runOnMainSync(() -> {
                selected.getLocationOnScreen(location);
                size[0] = selected.getWidth();
                size[1] = selected.getHeight();
                assertTrue("Decision WebView must have a visible viewport", selected.getLocalVisibleRect(visible));
            });
            double scale = size[0] / bounds.getDouble("width");
            float localX = (float)(bounds.getDouble("x") * scale), localY = (float)(bounds.getDouble("y") * scale);
            assertTrue("Decision option must be in the visible WebView: " + visible + " at " + localX + "," + localY,
                visible.contains((int)localX, (int)localY));
            float tapX = location[0] + localX, tapY = location[1] + localY;
            long time = SystemClock.uptimeMillis();
            MotionEvent touchDown = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, tapX, tapY, 0);
            MotionEvent touchUp = MotionEvent.obtain(time, time + 60, MotionEvent.ACTION_UP, tapX, tapY, 0);
            touchDown.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN); touchUp.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            instrumentation.sendPointerSync(touchDown); SystemClock.sleep(60); instrumentation.sendPointerSync(touchUp);
            touchDown.recycle(); touchUp.recycle();
            for (int attempt = 0; attempt < 60 && rendererField.get(activity) != null; attempt++) SystemClock.sleep(100);
            assertNull("Decision button must close its card without another approval", rendererField.get(activity));
            assertAgentBubble(activity, "Review the options carefully.");
            instrumentation.runOnMainSync(() -> {
                Button dismiss = findButton(activity.getWindow().getDecorView(), "Dismiss message");
                assertNotNull(dismiss); assertTrue(dismiss.performClick());
            });
            assertAgentBubble(activity, null);
            waitForOverlayWindows(app, 1);
            assertTrue(complete.createNewFile());
            for (int attempt = 0; attempt < 300 && !done.exists(); attempt++) SystemClock.sleep(100);
            assertTrue("MCP client confirmed same-session choice and cleanup", done.exists());
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
            app.stopService(new android.content.Intent(app, JoltService.class));
            invite.delete(); pending.delete(); ready.delete(); joltReady.delete(); bubbleReady.delete(); cardReady.delete(); complete.delete(); done.delete();
        }
    }

    private void assertAgentReplyActions(MainActivity activity, boolean expected) throws Exception {
        Field field = MainActivity.class.getDeclaredField("agentReplyActions"); field.setAccessible(true);
        View actions = (View) field.get(activity);
        getInstrumentation().runOnMainSync(() -> assertEquals(expected, actions.isShown()));
    }

    private View harnessConsentDecor(MainActivity activity) throws Exception {
        Field agentField = MainActivity.class.getDeclaredField("agent");
        agentField.setAccessible(true);
        Field peerField = AgentRendezvous.class.getDeclaredField("peer");
        peerField.setAccessible(true);
        Field dialogField = AgentPeer.class.getDeclaredField("dialog");
        dialogField.setAccessible(true);
        android.app.AlertDialog pending = (android.app.AlertDialog) dialogField.get(peerField.get(agentField.get(activity)));
        assertNotNull(pending);
        return pending.getWindow().getDecorView();
    }

    private void gatherLabels(View view, java.util.List<String> labels) {
        if (view instanceof android.widget.TextView) labels.add(((android.widget.TextView) view).getText().toString());
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) gatherLabels(((ViewGroup) view).getChildAt(i), labels);
    }

    private android.widget.ScrollView findConsentScroll(View view) {
        if (view instanceof android.widget.ScrollView && view.getVisibility() == View.VISIBLE && findButton(view, "Ask each time") != null) return (android.widget.ScrollView) view;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            android.widget.ScrollView child = findConsentScroll(((ViewGroup) view).getChildAt(i));
            if (child != null) return child;
        }
        return null;
    }

    private void captureHarness(MainActivity activity, String name) throws Exception {
        View decor = activity.getWindow().getDecorView();
        if (name.startsWith("harness-consent")) decor = harnessConsentDecor(activity);
        View shown = decor;
        AtomicReference<android.graphics.Bitmap> image = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            android.graphics.Bitmap rendered = android.graphics.Bitmap.createBitmap(shown.getWidth(), shown.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
            shown.draw(new android.graphics.Canvas(rendered));
            image.set(rendered);
        });
        try (java.io.FileOutputStream file = activity.openFileOutput(name + ".png", 0)) {
            image.get().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, file);
        }
    }

    private void waitForHarness(MainActivity activity, String expected) throws Exception {
        Field field = MainActivity.class.getDeclaredField("harnessConnection");
        field.setAccessible(true);
        HarnessConnectionView connection = (HarnessConnectionView) field.get(activity);
        AtomicReference<String> rendered = new AtomicReference<>();
        for (int attempt = 0; attempt < 100; attempt++) {
            getInstrumentation().runOnMainSync(() -> rendered.set(connection.getContentDescription().toString()));
            if (rendered.get().contains("Demo harness") && rendered.get().contains(expected)) {
                Field profileField = MainActivity.class.getDeclaredField("harnessProfile");
                profileField.setAccessible(true);
                HarnessProfile received = (HarnessProfile) profileField.get(activity);
                assertNotNull(received.avatar);
                assertEquals(android.graphics.Color.rgb(24, 121, 104), received.avatar.getPixel(32, 32));
                return;
            }
            SystemClock.sleep(100);
        }
        fail("Expected harness status " + expected + "; observed " + rendered.get());
    }

    private void assertAgentBubble(MainActivity activity, String expected) throws Exception {
        Field rowField = MainActivity.class.getDeclaredField("agentMessageRow"); rowField.setAccessible(true);
        Field messageField = MainActivity.class.getDeclaredField("agentMessage"); messageField.setAccessible(true);
        View row = (View) rowField.get(activity);
        Field titleField = MainActivity.class.getDeclaredField("cardTitle"); titleField.setAccessible(true);
        View title = (View) titleField.get(activity);
        android.widget.TextView message = (android.widget.TextView) messageField.get(activity);
        getInstrumentation().runOnMainSync(() -> {
            if (expected == null) assertFalse("No bubble should be visible", row.isShown());
            else {
                if (expected.startsWith("Review · ") || expected.startsWith("Choose · ")) {
                    assertFalse("No duplicate cue above the card", row.isShown());
                    assertTrue(title.isShown());
                    assertEquals(expected, title.getContentDescription().toString());
                } else assertTrue("Jolt bubble must be visible", row.isShown());
                assertTrue("Expected activity cue: " + message.getText(), message.getText().toString().contains(expected));
                assertTrue("Jolt cue must be accessible", message.getContentDescription().toString().contains(expected));
            }
        });
    }

    private void waitForOverlayWindows(Context context, int expected) throws Exception {
        for (int attempt = 0; attempt < 60; attempt++) {
            android.os.ParcelFileDescriptor fd = getInstrumentation().getUiAutomation().executeShellCommand("dumpsys window windows");
            int count = 0;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(new android.os.ParcelFileDescriptor.AutoCloseInputStream(fd)))) {
                String line;
                while ((line = reader.readLine()) != null) if (line.contains("Window #") && line.contains("u0 " + context.getPackageName() + "}")) count++;
            }
            if (count == expected) return;
            SystemClock.sleep(100);
        }
        fail("Expected " + expected + " actual Jolt overlay windows");
    }

    private void waitForFloating(MainActivity activity, boolean expected) throws Exception {
        Field field = MainActivity.class.getDeclaredField("joltActive"); field.setAccessible(true);
        for (int i = 0; i < 100; i++) { if (field.getBoolean(activity) == expected) return; SystemClock.sleep(100); }
        fail("Floating Jolt did not become " + expected);
    }
    private void injectTap(long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        try { getInstrumentation().getUiAutomation().injectInputEvent(event, true); } finally { event.recycle(); }
        SystemClock.sleep(60);
    }
    private void setDialogText(String value) throws Exception {
        for (int i = 0; i < 80; i++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            AccessibilityNodeInfo edit = findEditable(root);
            if (edit != null) {
                android.os.Bundle args = new android.os.Bundle(); args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
                if (edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return;
            }
            SystemClock.sleep(100);
        }
        fail("Reply input not found");
    }
    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isEditable()) return node;
        for (int i=0; i<node.getChildCount(); i++) { AccessibilityNodeInfo found = findEditable(node.getChild(i)); if (found != null) return found; }
        return null;
    }

    private void trustFixtureCertificate() throws Exception {
        KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
        keys.load(null, null);
        try (InputStream input = getInstrumentation().getContext().getAssets().open("tether_fixture_ca.pem")) {
            keys.setCertificateEntry("fixture", CertificateFactory.getInstance("X.509").generateCertificate(input));
        }
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(keys);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, managers.getTrustManagers(), null);
        HttpsURLConnection.setDefaultSSLSocketFactory(context.getSocketFactory());
    }

    private static JSONObject call(String method, String path, String token, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(ORIGIN + path).openConnection();
        connection.setRequestMethod(method); connection.setConnectTimeout(5000); connection.setReadTimeout(5000);
        if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            connection.setDoOutput(true); connection.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream output = connection.getOutputStream()) { output.write(body.toString().getBytes("UTF-8")); }
        }
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream result = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) != -1) result.write(buffer, 0, count);
            return new JSONObject(result.toString("UTF-8"));
        } finally { connection.disconnect(); }
    }

    private void awaitContains(String text) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(text)) {
                if (node.isVisibleToUser() && node.getText() != null && node.getText().toString().contains(text)) return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("Missing visible warning " + text);
    }

    private void awaitVisible(String text) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(text)) {
                if (node.isVisibleToUser() && text.contentEquals(node.getText())) return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("Missing visible state " + text);
    }

    private void capture(String name) throws Exception {
        getInstrumentation().waitForIdleSync();
        SystemClock.sleep(200);
        android.graphics.Bitmap image = getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull(image);
        java.io.File file = new java.io.File(getInstrumentation().getTargetContext().getFilesDir(), "connection-state-" + name + ".png");
        try (java.io.FileOutputStream output = new java.io.FileOutputStream(file)) {
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
        } finally { image.recycle(); }
    }

    private void dismissPendingWindow(MainActivity activity) throws Exception {
        Field connectionField = MainActivity.class.getDeclaredField("agent");
        connectionField.setAccessible(true);
        Field peerField = AgentRendezvous.class.getDeclaredField("peer");
        peerField.setAccessible(true);
        AgentPeer peer = (AgentPeer) peerField.get(connectionField.get(activity));
        Field dialogField = AgentPeer.class.getDeclaredField("dialog");
        dialogField.setAccessible(true);
        getInstrumentation().runOnMainSync(() -> {
            try {
                android.app.AlertDialog dialog = (android.app.AlertDialog) dialogField.get(peer);
                assertNotNull(dialog);
                dialog.dismiss();
            } catch (IllegalAccessException error) { throw new AssertionError(error); }
        });
    }

    private void click(String text) throws Exception {
        for (int attempt = 0; attempt < 160; attempt++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(text)) {
                if (node.getText() == null || !text.equalsIgnoreCase(node.getText().toString())) continue;
                android.graphics.Rect bounds = new android.graphics.Rect(); node.getBoundsInScreen(bounds);
                if (bounds.isEmpty()) continue;
                long down = SystemClock.uptimeMillis();
                injectTap(down, MotionEvent.ACTION_DOWN, bounds.centerX(), bounds.centerY());
                injectTap(down, MotionEvent.ACTION_UP, bounds.centerX(), bounds.centerY());
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("Could not click " + text);
    }

    private void waitForAgentConnected(MainActivity activity) throws Exception {
        for (int attempt = 0; attempt < 320; attempt++) {
            AtomicReference<Button> button = new AtomicReference<>();
            getInstrumentation().runOnMainSync(() -> button.set(findButton(activity.getWindow().getDecorView(), "✓ Connected ›")));
            if (button.get() != null) {
                SystemClock.sleep(400);
                int expanded = (int) (232 * activity.getResources().getDisplayMetrics().density + .5f);
                assertTrue("Connected action collapses from its expanded width", button.get().getLayoutParams().width < expanded);
                assertEquals("Assistant connected. Open connection details", button.get().getContentDescription().toString());
                return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("Agent connection state was not displayed");
    }

    private String awaitRemote(String prefix, long timeout) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < deadline) {
            String value = remote.poll(200, TimeUnit.MILLISECONDS);
            if (value != null && value.startsWith(prefix)) return value;
        }
        throw new AssertionError("Missing remote event " + prefix);
    }

    private String evaluate(WebView view, String script) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> result = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> view.evaluateJavascript(script, value -> { result.set(value); done.countDown(); }));
        assertTrue("JavaScript evaluation timed out", done.await(5, TimeUnit.SECONDS));
        return result.get();
    }

    private static Button findButton(View view, String label) {
        if (view instanceof Button && label.contentEquals(((Button) view).getText())) return (Button) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                Button result = findButton(group.getChildAt(index), label);
                if (result != null) return result;
            }
        }
        return null;
    }
}
