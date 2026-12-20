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
        store.clear();
        assertNull(new AgentPairingStore(context).read());
        assertTrue(store.write(value));
        assertEquals(value.toString(), store.read().toString());
        store.clear();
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
            click("Set up background Jolt");
            click("Allow restore");
            waitFor(() -> context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).getBoolean("agentBackgroundAttention", false), "Background attention opt-in completed", 30_000);
            click("Keep this pairing until I revoke it");
            click("Grant session");
            waitFor(() -> state(activity).startsWith("connected:"), "Persistent grant connects", 60_000);
            assertNotNull("Owner-approved pairing is persisted", store.read());
            new File(directory, "pairing-connected").createNewFile();

            shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(1000);
            new File(directory, "pairing-background").createNewFile();
            waitFor(() -> new File(directory, "pairing-reconnected").exists(), "Machine peer reconnected in background", 120_000);
            shell("am start -f 0x10020000 -n " + pkg + "/chat.dclaze.tether.browser.MainActivity");
            waitFor(() -> state(activity).startsWith("connected:"), "Background reconnection is still active", 30_000);
            assertNotNull(store.read());

            click("Agent full");
            click("Disconnect");
            waitFor(() -> "stopped".equals(state(activity)), "Owner revoked pairing", 30_000);
            assertNull("Revocation destroys stored credential", store.read());
            new File(directory, "pairing-revoked").createNewFile();
            waitFor(() -> new File(directory, "pairing-verified").exists(), "Machine observed revocation", 60_000);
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
