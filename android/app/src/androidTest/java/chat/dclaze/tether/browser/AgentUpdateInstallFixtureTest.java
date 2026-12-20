package chat.dclaze.tether.browser;

import android.test.AndroidTestCase;
import java.io.File;

/** Optional on-device fixture: a newer same-signer APK in the app's private files directory. */
public final class AgentUpdateInstallFixtureTest extends AndroidTestCase {
    private File fixture() {
        File candidate = new File(getContext().getFilesDir(), "agent-update-fixture.apk");
        return candidate.isFile() ? candidate : null;
    }

    public void testRejectsRevokedAuthorizationBeforeCommit() throws Exception {
        File candidate = fixture();
        if (candidate == null) return;
        assertTrue("Fixture needs Android install permission", getContext().getPackageManager().canRequestPackageInstalls());
        long installed = TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext()));
        long version = TetherUpdates.versionCode(TetherUpdates.validateApk(getContext(), candidate));
        assertTrue(version > installed);
        AgentSelfUpdate.setEnabled(getContext(), true);
        AgentSelfUpdate.install(getContext(), candidate, version, () -> false);
        assertEquals("cancelled", AgentSelfUpdate.status(getContext()).getString("state"));
        assertEquals(installed, TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext())));
    }

    public void testCancelPendingApprovalOnRevocation() throws Exception {
        if (fixture() == null || !"approval_required".equals(AgentSelfUpdate.status(getContext()).optString("state"))) return;
        long installed = TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext()));
        AgentSelfUpdate.cancelOnRevocation(getContext());
        assertEquals("cancelled", AgentSelfUpdate.status(getContext()).getString("state"));
        assertEquals(installed, TetherUpdates.versionCode(TetherUpdates.installedPackage(getContext())));
    }

    public void testInstallNewerFixture() throws Exception {
        File candidate = fixture();
        if (candidate == null) return;
        assertTrue("Fixture needs Android install permission", getContext().getPackageManager().canRequestPackageInstalls());
        AgentSelfUpdate.setEnabled(getContext(), true);
        long version = TetherUpdates.versionCode(TetherUpdates.validateApk(getContext(), candidate));
        AgentSelfUpdate.install(getContext(), candidate, version, () -> true);
    }
}
