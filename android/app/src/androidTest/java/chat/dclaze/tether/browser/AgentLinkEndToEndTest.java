package chat.dclaze.tether.browser;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.accessibility.AccessibilityNodeInfo;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/** Synthetic, actual MCP-generated one-time links; Android resolver constrained to the test package. */
@SuppressWarnings("deprecation")
public final class AgentLinkEndToEndTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public AgentLinkEndToEndTest() { super(MainActivity.class); }

    public void testUpdateContinuityFixture() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        File directory = context.getFilesDir();
        if (!BuildConfig.SHARE_RELAY_FIXTURE || !new File(directory, "agent-update-fixture.apk").isFile()) return;
        AgentSelfUpdate.setEnabled(context, true);
        context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
            .putBoolean("keepSessionOnSwitch", true).putBoolean("agentBackgroundAttention", false)
            .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
        setActivityIntent(connectIntent(context, readLink(directory, "agent-update-link.txt")));
        MainActivity activity = getActivity();
        waitFor(() -> "approval-pending".equals(state(activity)), "Review test update connection");
        click("Ask each time");
        click("Connect");
        waitFor(() -> state(activity).startsWith("connected:"), "Connected before install");
        waitFor(() -> {
            String state = AgentSelfUpdate.status(context).optString("state");
            return "failed".equals(state) || "cancelled".equals(state);
        }, "Package replacement should restart the app");
        fail("Installation failed or was cancelled");
    }

    public void testAssistantGeneratedLink() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        Context context=getInstrumentation().getTargetContext();
        File directory=context.getFilesDir();
        SSLSocketFactory previous=HttpsURLConnection.getDefaultSSLSocketFactory();
        try {
            if (BuildConfig.AGENT_SIGNALING_ORIGIN.startsWith("https://localhost:")) trustFixture();
            context.getSharedPreferences(MainActivity.class.getName(),Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown",true).putLong("tetherUpdateLastCheck",System.currentTimeMillis()).commit();
            new File(directory,"agent-link-ready").createNewFile();
            String denied=readLink(directory,"agent-link-deny.txt");
            Intent cold=connectIntent(context,denied);
            setActivityIntent(cold);
            MainActivity activity=getActivity();
            waitFor(() -> "approval-pending".equals(state(activity)),"Cold-start link requests approval");
            assertNull("Capability consumed from Intent",activity.getIntent().getData());
            new File(directory,"agent-link-deny-visible").createNewFile();
            waitFor(() -> new File(directory,"agent-link-deny-now").exists(),"MCP confirmed no authority");
            click("Deny");
            waitFor(() -> "stopped".equals(state(activity)),"Deny disconnects");

            String approved=readLink(directory,"agent-link-approve.txt");
            getInstrumentation().runOnMainSync(() -> activity.startActivity(connectIntent(context,approved.replace("#","?unexpected=1#"))));
            SystemClock.sleep(600);
            assertEquals("Query-bearing links rejected","stopped",state(activity));
            Intent fallback=Intent.parseUri("intent://"+approved.substring("https://".length())
                +"#Intent;scheme=https;package="+context.getPackageName()+";end",Intent.URI_INTENT_SCHEME);
            assertEquals("Package-targeted fallback preserves capability only in fragment",approved,fallback.getDataString());
            assertEquals(context.getPackageName(),fallback.getPackage());
            fallback.addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            assertNotNull(context.getPackageManager().resolveActivity(fallback,0));
            getInstrumentation().runOnMainSync(() -> activity.startActivity(fallback));
            waitFor(() -> "approval-pending".equals(state(activity)),"Warm fallback link requests approval");
            assertNull(activity.getIntent().getData());
            new File(directory,"agent-link-approve-visible").createNewFile();
            waitFor(() -> new File(directory,"agent-link-approve-now").exists(),"MCP confirmed no authority");
            click("Ask each time"); click("Connect");
            waitFor(() -> state(activity).startsWith("connected:"),"One explicit grant connects the same MCP");
            AgentRendezvous agent=(AgentRendezvous)field(activity,"agent");
            getInstrumentation().runOnMainSync(() -> assertFalse("An active peer cannot be replaced by another link",agent.adoptAgentLink(approved)));
            assertTrue(state(activity).startsWith("connected:"));
            new File(directory,"agent-link-connected").createNewFile();
            waitFor(() -> {
                try {
                    android.widget.TextView message=(android.widget.TextView)field(activity,"agentMessage");
                    return message.getText().toString().contains("Synthetic link message");
                } catch(Exception failure){throw new AssertionError(failure);}
            },"Actual linked assistant message rendered");
            new File(directory,"agent-link-message").createNewFile();
            waitFor(() -> "stopped".equals(state(activity)),"Assistant disconnected");
            getInstrumentation().runOnMainSync(() -> activity.startActivity(connectIntent(context,approved)));
            SystemClock.sleep(1200);
            waitFor(() -> "stopped".equals(state(activity)),"Consumed invite cannot connect again");
            assertNull(activity.getIntent().getData());
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
            File[] files=directory.listFiles((dir,name) -> name.startsWith("agent-link-"));
            if(files!=null) for(File file:files) file.delete();
        }
    }

    private Intent connectIntent(Context context,String link) {
        Intent intent=new Intent(Intent.ACTION_VIEW,Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE)
            .setPackage(context.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        assertNotNull("Configured HTTPS connect path resolves to Tether",context.getPackageManager().resolveActivity(intent,0));
        return intent;
    }

    private String readLink(File directory,String name)throws Exception {
        File file=new File(directory,name);
        waitFor(file::exists,"Assistant generated private fixture link");
        String link=new String(Files.readAllBytes(file.toPath()),java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(file.delete());
        return link;
    }

    private static String state(MainActivity activity) {
        try { return (String)field(activity,"agentState"); }
        catch(Exception failure) { throw new AssertionError(failure); }
    }
    private static Object field(Object target,String name)throws Exception {
        java.lang.reflect.Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);
    }
    private void click(String label) {
        waitFor(() -> {
            AccessibilityNodeInfo root=getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if(root==null)return false;
            for(AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText(label)) {
                if(node.getText()!=null&&label.equalsIgnoreCase(node.getText().toString())&&node.performAction(AccessibilityNodeInfo.ACTION_CLICK))return true;
            }
            return false;
        },"Click "+label);
    }
    private void waitFor(java.util.function.BooleanSupplier condition,String reason) {
        long end=SystemClock.elapsedRealtime()+60000;
        while(SystemClock.elapsedRealtime()<end){if(condition.getAsBoolean())return;SystemClock.sleep(100);}
        fail(reason);
    }
    private void trustFixture()throws Exception {
        KeyStore keys=KeyStore.getInstance(KeyStore.getDefaultType());keys.load(null,null);
        try(InputStream input=getInstrumentation().getContext().getAssets().open("tether_fixture_ca.pem")) {
            keys.setCertificateEntry("fixture",CertificateFactory.getInstance("X.509").generateCertificate(input));
        }
        TrustManagerFactory managers=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());managers.init(keys);
        SSLContext ssl=SSLContext.getInstance("TLS");ssl.init(null,managers.getTrustManagers(),null);
        HttpsURLConnection.setDefaultSSLSocketFactory(ssl.getSocketFactory());
    }
}
