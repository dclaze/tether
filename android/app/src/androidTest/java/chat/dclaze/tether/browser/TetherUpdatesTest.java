package chat.dclaze.tether.browser;

import android.test.AndroidTestCase;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;

public final class TetherUpdatesTest extends AndroidTestCase {
    public void testUpdateContinuationIsBoundToVersionAndConsumedOnce() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        PendingAgentInvitationStore vault = new PendingAgentInvitationStore(getContext(), true);
        JSONObject saved = new JSONObject().put("id","aaaaaaaaaaaaaaaaaaaaaa")
            .put("hostToken","bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
            .put("key","ccccccccccccccccccccccccccccccccccccccccccc")
            .put("origin", BuildConfig.AGENT_SIGNALING_ORIGIN.replaceFirst("/$", ""))
            .put("target", BuildConfig.VERSION_CODE).put("expiresAt", System.currentTimeMillis()+60000);
        try {
            AgentSelfUpdate.setEnabled(getContext(), true);
            AgentSelfUpdate.record(getContext(), "verifying", BuildConfig.VERSION_CODE, -1);
            getContext().getSharedPreferences(MainActivity.class.getName(), 0).edit().putBoolean("keepSessionOnSwitch",true).commit();
            assertTrue(vault.write(saved));
            assertNotNull(UpdateContinuation.take(getContext()));
            assertNull(UpdateContinuation.take(getContext()));
            assertTrue(vault.write(saved.put("target", BuildConfig.VERSION_CODE - 1)));
            assertNull(UpdateContinuation.take(getContext()));
            assertTrue(vault.write(saved.put("target", BuildConfig.VERSION_CODE).put("expiresAt", 1)));
            assertNull(UpdateContinuation.take(getContext()));
            assertTrue(vault.write(saved.put("expiresAt", System.currentTimeMillis()+60000)));
            AgentSelfUpdate.cancelOnRevocation(getContext());
            assertNull(UpdateContinuation.take(getContext()));
            assertTrue(vault.write(saved));
            AgentSelfUpdate.setEnabled(getContext(), false);
            assertNull(UpdateContinuation.take(getContext()));
        } finally {
            vault.clear();
            AgentSelfUpdate.setEnabled(getContext(), false);
        }
    }
    public void testAgentUpdateRequiresExplicitOptIn() throws Exception {
        AgentSelfUpdate.setEnabled(getContext(), false);
        assertFalse(TetherUpdates.requestAgentUpdate(getContext(), () -> true));
        assertFalse(AgentSelfUpdate.status(getContext()).getBoolean("enabled"));
    }

    public void testReportInstalledOnlyAfterVersionReadback() throws Exception {
        long installed = TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext()));
        AgentSelfUpdate.record(getContext(), "verifying", installed + 1, -1);
        assertEquals("verifying", AgentSelfUpdate.status(getContext()).getString("state"));
        AgentSelfUpdate.record(getContext(), "verifying", installed, -1);
        assertEquals("installed", AgentSelfUpdate.status(getContext()).getString("state"));
        AgentSelfUpdate.setEnabled(getContext(), false);
    }

    public void testFailedAbandonPreservesTargetSessionAndReadback() throws Exception {
        long installed = TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext()));
        android.content.SharedPreferences prefs = getContext().getSharedPreferences("agent-self-update", 0);
        AgentSelfUpdate.record(getContext(), "installing", installed + 1, Integer.MAX_VALUE);
        AgentSelfUpdate.cancelPending(getContext(), id -> { throw new SecurityException("Already committed"); });
        assertEquals("unresolved", AgentSelfUpdate.status(getContext()).getString("state"));
        assertEquals(installed + 1, prefs.getLong("target", -1));
        assertEquals(Integer.MAX_VALUE, prefs.getInt("session", -1));
        assertTrue(prefs.getBoolean("cancelApproval", false));
        AgentSelfUpdate.setEnabled(getContext(), false);
        assertEquals(installed + 1, prefs.getLong("target", -1));
        assertFalse(AgentSelfUpdate.enabled(getContext()));
        // Simulate readback after an already accepted commit won the cancellation race.
        AgentSelfUpdate.record(getContext(), "unresolved", installed, Integer.MAX_VALUE);
        assertEquals("installed", AgentSelfUpdate.status(getContext()).getString("state"));
    }

    public void testSuccessfulAbandonRetainsTargetUntilReadback() throws Exception {
        long installed = TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext()));
        AgentSelfUpdate.record(getContext(), "approval_required", installed + 1, 42);
        AgentSelfUpdate.cancelPending(getContext(), id -> assertEquals(42, id));
        assertEquals("cancelled", AgentSelfUpdate.status(getContext()).getString("state"));
        assertEquals(installed + 1, AgentSelfUpdate.status(getContext()).getLong("targetVersionCode"));
        AgentSelfUpdate.setEnabled(getContext(), false);
        assertEquals(installed + 1, AgentSelfUpdate.status(getContext()).getLong("targetVersionCode"));
    }

    public void testRevokedUnresolvedSessionCannotResurrectApproval() throws Exception {
        long installed = TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext()));
        android.content.SharedPreferences prefs = getContext().getSharedPreferences("agent-self-update", 0);
        AgentSelfUpdate.setEnabled(getContext(), true);
        AgentSelfUpdate.record(getContext(), "installing", installed + 1, Integer.MAX_VALUE);
        AgentSelfUpdate.record(getContext(), "unresolved", installed + 1, Integer.MAX_VALUE);
        AgentSelfUpdate.cancelOnRevocation(getContext());
        assertTrue("Revocation must invalidate delayed approvals", prefs.getBoolean("cancelApproval", false));
        android.content.Intent delayed = new android.content.Intent("chat.dclaze.tether.UPDATE_RESULT")
            .putExtra(android.content.pm.PackageInstaller.EXTRA_SESSION_ID, Integer.MAX_VALUE)
            .putExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(android.content.Intent.EXTRA_INTENT, new android.content.Intent(android.content.Intent.ACTION_VIEW));
        new AgentSelfUpdate().onReceive(getContext(), delayed);
        assertFalse("A late callback cannot resurrect approval", "approval_required".equals(AgentSelfUpdate.status(getContext()).getString("state")));
        assertEquals(installed + 1, prefs.getLong("target", -1));
        assertEquals(installed, AgentSelfUpdate.status(getContext()).getLong("installedVersionCode"));
        AgentSelfUpdate.setEnabled(getContext(), false);
    }

    public void testAutomaticChecksRetryAndRecoverFromClockChange() {
        long now = 100_000_000L;
        assertTrue(TetherUpdates.due(now, 0, 0));
        assertFalse(TetherUpdates.due(now, now - 899999, 0));
        assertFalse(TetherUpdates.due(now, 0, now - 299999));
        assertTrue(TetherUpdates.due(now, now - 900000, now - 300000));
        assertTrue(TetherUpdates.due(now, now + 1, now + 1));
    }

    public void testStandardPreviewAfterDiagnostics() throws Exception {
        String diagnostic = "android-preview-20261221-26-diagnostics";
        String standard = "android-preview-20261227-27";
        JSONArray feed = new JSONArray().put(release(diagnostic, url(diagnostic)));
        assertNull(TetherUpdates.selectRelease(feed));
        assertEquals(standard, TetherUpdates.selectRelease(feed.put(release(standard, url(standard)))).tag);
    }

    private JSONObject release(String tag, String url) throws Exception {
        return new JSONObject().put("tag_name", tag).put("draft", false).put("prerelease", true)
            .put("assets", new JSONArray().put(new JSONObject().put("name", "tether-browser-preview.apk")
                .put("browser_download_url", url)));
    }

    private String url(String tag) {
        return "https://github.com/dclaze/tether/releases/download/" + tag + "/tether-browser-preview.apk";
    }

    public void testOrdersPreviewTagsNumerically() throws Exception {
        String nine = "android-preview-20261219-9";
        String twelve = "android-preview-20261219-12";
        JSONArray releases = new JSONArray().put(release(nine, url(nine))).put(release(twelve, url(twelve)));
        assertEquals(twelve, TetherUpdates.selectRelease(releases).tag);
    }

    public void testRejectsUntrustedAssetsAndDrafts() throws Exception {
        String tag = "android-preview-20261219-12";
        assertNull(TetherUpdates.selectRelease(new JSONArray().put(release(tag, "https://evil.example/file.apk"))));
        assertNull(TetherUpdates.selectRelease(new JSONArray().put(release(tag, url(tag)).put("draft", true))));
        assertNull(TetherUpdates.selectRelease(new JSONArray().put(release(tag, url(tag)).put("prerelease", false))));
        assertNull(TetherUpdates.selectRelease(new JSONArray().put(release("android-preview-../../evil", url(tag)))));
    }

    public void testOnlyAllowlistedHttpsRedirects() {
        assertTrue(TetherUpdates.allowedUrl("https://release-assets.githubusercontent.com/asset?token=example", false));
        assertFalse(TetherUpdates.allowedUrl("http://github.com/file", false));
        assertFalse(TetherUpdates.allowedUrl("https://github.com.evil.example/file", false));
        assertFalse(TetherUpdates.allowedUrl("https://github.com@evil.example/file", false));
        assertFalse(TetherUpdates.allowedUrl("https://github.com:444/file", false));
        assertFalse(TetherUpdates.allowedUrl("https://github.com/file", true));
    }

    public void testValidatesOwnInstalledApk() throws Exception {
        File installed = new File(getContext().getApplicationInfo().sourceDir);
        assertEquals(getContext().getPackageName(), TetherUpdates.validateApk(getContext(), installed).packageName);
    }

    public void testRejectsInvalidAndOtherPackageApks() throws Exception {
        File invalid = File.createTempFile("invalid-update", ".apk", getContext().getCacheDir());
        try {
            try (FileOutputStream output = new FileOutputStream(invalid)) { output.write(1); }
            try {
                TetherUpdates.validateApk(getContext(), invalid);
                fail("Invalid APK accepted");
            } catch (SecurityException expected) { }
            File system = new File(getContext().getPackageManager().getApplicationInfo("com.android.settings", 0).sourceDir);
            try {
                TetherUpdates.validateApk(getContext(), system);
                fail("Different package accepted");
            } catch (SecurityException expected) { }
        } finally { invalid.delete(); }
    }
}
