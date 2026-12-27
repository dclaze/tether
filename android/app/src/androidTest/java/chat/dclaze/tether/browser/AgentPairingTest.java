package chat.dclaze.tether.browser;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

@SuppressWarnings("deprecation")
public final class AgentPairingTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public AgentPairingTest() { super(MainActivity.class); }

    public void testTemporaryCloseReceiptPolicy() {
        assertNull(PairingClosePolicy.reason(false, false, false, "stopped", "denied"));
        assertNull(PairingClosePolicy.reason(true, true, false, "stopped", "denied"));
        assertNull(PairingClosePolicy.reason(true, false, true, "stopped", "denied"));
        assertEquals("denied", PairingClosePolicy.reason(true, false, false, "stopped", "denied"));
        assertEquals("cancelled", PairingClosePolicy.reason(true, false, false, "stopped", "cancelled"));
        assertEquals("error", PairingClosePolicy.reason(true, false, false, "stopped", "error"));
        assertEquals("expired", PairingClosePolicy.reason(true, false, false, "invite-expired", null));
        assertEquals("ended", PairingClosePolicy.reason(true, false, false, "stopped", null));
        assertEquals("ended", PairingClosePolicy.reason(true, false, false, "stopped", "private text"));
    }

    public void testEncryptedStoreAndRevocation() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        AgentPairingStore store = new AgentPairingStore(context);
        store.clear();
        JSONObject value = new JSONObject().put("phoneToken", "A".repeat(43)).put("pairKey", "B".repeat(43));
        assertTrue(store.write(value));
        assertEquals(value.toString(), new AgentPairingStore(context).read().toString());
        String encrypted = context.getSharedPreferences("agentPairing", Context.MODE_PRIVATE).getString("pairing", "");
        assertFalse(encrypted.contains(value.getString("phoneToken")));
        assertFalse(encrypted.contains(value.getString("pairKey")));
        value.put("origin", BuildConfig.AGENT_SIGNALING_ORIGIN).put("pairId", "C".repeat(22));
        assertTrue(store.write(value));
        assertTrue(store.markRevocationPending(value));
        AgentPairingStore restarted = new AgentPairingStore(context);
        assertNull("Revocation tombstone can never reload as consent", restarted.read());
        assertTrue(restarted.hasPendingRevocation());
        assertEquals(value.getString("phoneToken"), restarted.readPendingRevocation().getString("phoneToken"));
        assertFalse(restarted.readPendingRevocation().has("pairKey"));
        assertFalse("New durable grant cannot overwrite offline revocation", restarted.write(value));
        store.clear();
        assertNull(new AgentPairingStore(context).read());
        assertTrue(store.write(value));
        assertEquals(value.toString(), store.read().toString());
        store.clear();
    }

    public void testFailedDurableRevocationWriteDestroysActiveKey() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        AgentPairingStore real = new AgentPairingStore(context);
        real.clear();
        JSONObject grant = new JSONObject().put("origin", BuildConfig.AGENT_SIGNALING_ORIGIN)
            .put("pairId", "C".repeat(22)).put("phoneToken", "A".repeat(43)).put("pairKey", "B".repeat(43));
        assertTrue(real.write(grant));
        android.content.SharedPreferences preferences = context.getSharedPreferences("agentPairing", Context.MODE_PRIVATE);
        android.content.SharedPreferences failing = (android.content.SharedPreferences) java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class[]{android.content.SharedPreferences.class}, (proxy, method, args) -> {
                if (!"edit".equals(method.getName())) return method.invoke(preferences, args);
                return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{android.content.SharedPreferences.Editor.class}, (editor, operation, values) ->
                    "commit".equals(operation.getName()) ? false : "apply".equals(operation.getName()) ? null : editor);
            });
        try {
            AgentPairingStore failingStore = new AgentPairingStore(failing);
            assertFalse(failingStore.markRevocationPending(grant));
            failingStore.failClosedRevocation(grant);
            assertNull(real.read());
            assertTrue(real.hasUnresolvedRevocation());
            assertEquals(grant.getString("phoneToken"), real.readPendingRevocation().getString("phoneToken"));
            // Simulate a fresh process by removing in-memory emergency state.
            java.lang.reflect.Field memory = AgentPairingStore.class.getDeclaredField("emergencyRevocation");
            java.lang.reflect.Field marker = AgentPairingStore.class.getDeclaredField("unresolvedMarker");
            memory.setAccessible(true); marker.setAccessible(true);
            memory.set(null, null); marker.set(null, null);
            AgentPairingStore reopened = new AgentPairingStore(context);
            assertNull("Old encrypted grant cannot be decrypted after restart", reopened.read());
            assertTrue("Keystore marker retains unresolved revocation state", reopened.hasPendingRevocation());
            assertTrue(reopened.hasUnresolvedRevocation());
            assertNull("No credential is available for a false confirmation", reopened.readPendingRevocation());
        } finally { real.clear(); }
    }

    public void testBlockedNotificationChannelDeniesBackgroundPairing() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE) return;
        Context context = getInstrumentation().getTargetContext();
        shell("pm grant " + context.getPackageName() + " android.permission.POST_NOTIFICATIONS");
        android.app.NotificationManager notifications = context.getSystemService(android.app.NotificationManager.class);
        assertTrue(notifications.areNotificationsEnabled());
        for (String channel : new String[]{"pairing-test-agent-session", "pairing-test-jolt"}) {
            try {
                notifications.createNotificationChannel(new android.app.NotificationChannel(channel, channel,
                    android.app.NotificationManager.IMPORTANCE_NONE));
                assertEquals(android.app.NotificationManager.IMPORTANCE_NONE, notifications.getNotificationChannel(channel).getImportance());
                assertFalse("A blocked required channel prevents background authority", AgentSessionService.notificationsVisible(context, channel));
            } finally { notifications.deleteNotificationChannel(channel); }
        }
    }

    public void testLeaseWatchdogWhileNetworkPollStalled() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit().putBoolean("agentBackgroundAttention", true).commit();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("pm grant " + context.getPackageName() + " android.permission.POST_NOTIFICATIONS");
        java.lang.reflect.Constructor<AgentRendezvous> constructor = AgentRendezvous.class.getDeclaredConstructor(Context.class, AgentRendezvous.BackgroundLifecycle.class);
        constructor.setAccessible(true);
        java.util.concurrent.atomic.AtomicReference<AgentRendezvous> session = new java.util.concurrent.atomic.AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            try {
                AgentRendezvous rendezvous = constructor.newInstance(context, new AgentRendezvous.BackgroundLifecycle() {});
                session.set(rendezvous);
                setField(rendezvous, "pairing", new JSONObject());
                setField(rendezvous, "approved", true);
                setField(rendezvous, "pairPollInFlight", true); // Model a poll blocked in the network executor.
                java.lang.reflect.Method record = AgentRendezvous.class.getDeclaredMethod("recordPairContact", long.class);
                record.setAccessible(true);
                record.invoke(rendezvous, SystemClock.elapsedRealtime() - 44_500);
                assertTrue(rendezvous.authorizationActive());
            } catch (Exception error) { throw new AssertionError(error); }
        });
        waitFor(() -> {
            try { return !(Boolean) getField(session.get(), "approved"); }
            catch (Exception failure) { throw new AssertionError(failure); }
        }, "Main watchdog closes the transport despite stalled network", 5000);
        getInstrumentation().runOnMainSync(() -> {
            assertFalse("Expired pair cannot authorize any action", session.get().authorizationActive());
            try {
                assertTrue((Boolean) getField(session.get(), "pairPollInFlight"));
                assertNotNull(getField(session.get(), "pairing"));
                setField(session.get(), "pairing", null);
            } catch (Exception failure) { throw new AssertionError(failure); }
            session.get().close();
        });
    }

    private static Object getField(Object target, String name) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** Local TLS fixture with an independent desktop machine peer. */
    public void testPersistentPairing() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || !BuildConfig.AGENT_SIGNALING_ORIGIN.startsWith("https://localhost:")) return;
        Context context = getInstrumentation().getTargetContext();
        AgentPairingStore store = new AgentPairingStore(context);
        store.clear();
        File directory = context.getFilesDir();
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        try {
            trustFixture();
            context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .putBoolean("joltPromptShown", true).putBoolean("agentBackgroundAttention", false)
                .putBoolean("agentRestoreJolt", false).putBoolean("joltSoundEnabled", false)
                .putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
            String pkg = context.getPackageName();
            shell("appops set " + pkg + " SYSTEM_ALERT_WINDOW allow");
            shell("pm grant " + pkg + " android.permission.POST_NOTIFICATIONS");
            new File(directory, "pairing-ready").createNewFile();
            String link = readLink(directory, "pairing-link");
            setActivityIntent(new Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(pkg));
            MainActivity activity = getActivity();
            waitFor(() -> "approval-pending".equals(state(activity)), "Pairing link requires consent", 60_000);
            assertNull("Pairing is not saved before consent", store.read());
            click("Grant session");
            click("Set up background Jolt");
            click("Allow restore");
            waitFor(() -> context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).getBoolean("agentBackgroundAttention", false), "Background attention opt-in completed", 30_000);
            click("Grant session");
            click("Keep this pairing until I revoke it");
            click("Connect");
            waitFor(() -> state(activity).startsWith("connected:"), "Persistent grant connects", 60_000);
            assertNotNull("Owner-approved pairing is persisted", store.read());
            new File(directory, "pairing-connected").createNewFile();

            shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(1000);
            new File(directory, "pairing-background").createNewFile();
            waitFor(() -> new File(directory, "pairing-reconnected").exists(), "Machine peer reconnected in background", 240_000);
            shell("am start -f 0x10020000 -n " + pkg + "/chat.dclaze.tether.browser.MainActivity");
            waitFor(() -> state(activity).startsWith("connected:"), "Background reconnection is still active", 30_000);
            assertNotNull(store.read());

            click("✓ Connected ›");
            click("Disconnect");
            waitFor(() -> "pairing-revoking".equals(state(activity)), "Owner revoked locally while broker unavailable", 30_000);
            assertNull("Local pair cannot authorize reconnection", store.read());
            assertNotNull("Encrypted revocation tombstone retained", new AgentPairingStore(context).readPendingRevocation());
            new File(directory, "pairing-revoked").createNewFile();
            waitFor(() -> new File(directory, "pairing-retry-offline").exists(), "Offline revocation retry attempted", 30_000);
            assertTrue("Failed retry retains revocation intent", new AgentPairingStore(context).hasPendingRevocation());
            new File(directory, "pairing-offline-verified").createNewFile();
            waitFor(() -> new File(directory, "pairing-verified").exists(), "Machine observed revocation", 90_000);
            waitFor(() -> !store.hasPendingRevocation() && "stopped".equals(state(activity)), "Confirmed revocation clears tombstone", 30_000);
            assertNull(store.read());
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
            store.clear();
            File[] files = directory.listFiles((dir, name) -> name.startsWith("pairing-"));
            if (files != null) for (File file : files) file.delete();
        }
    }

    private String readLink(File dir, String name) throws Exception {
        File file = new File(dir, name);
        waitFor(file::exists, "Machine generated pair link", 60_000);
        String link = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        assertTrue(file.delete());
        return link;
    }

    private static String state(MainActivity activity) {
        try {
            java.lang.reflect.Field field = MainActivity.class.getDeclaredField("agentState");
            field.setAccessible(true);
            return (String) field.get(activity);
        } catch (Exception failure) { throw new AssertionError(failure); }
    }

    private void click(String label) {
        waitFor(() -> {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root == null) return false;
            for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(label)) {
                if (node.getText() != null && label.equalsIgnoreCase(node.getText().toString())
                    && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            return false;
        }, "Click " + label, 30_000);
    }

    private void shell(String command) throws Exception {
        try (android.os.ParcelFileDescriptor fd = getInstrumentation().getUiAutomation().executeShellCommand(command);
             InputStream input = new android.os.ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            byte[] buffer = new byte[1024];
            while (input.read(buffer) >= 0) { }
        }
    }

    private void waitFor(java.util.function.BooleanSupplier condition, String reason, long timeout) {
        long end = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < end) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(100);
        }
        fail(reason);
    }

    private void trustFixture() throws Exception {
        KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
        keys.load(null, null);
        try (InputStream input = getInstrumentation().getContext().getAssets().open("tether_fixture_ca.pem")) {
            keys.setCertificateEntry("fixture", CertificateFactory.getInstance("X.509").generateCertificate(input));
        }
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(keys);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, managers.getTrustManagers(), null);
        HttpsURLConnection.setDefaultSSLSocketFactory(ssl.getSocketFactory());
    }
}
