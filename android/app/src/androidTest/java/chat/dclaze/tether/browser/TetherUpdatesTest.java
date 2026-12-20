package chat.dclaze.tether.browser;

import android.test.AndroidTestCase;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;

public final class TetherUpdatesTest extends AndroidTestCase {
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
