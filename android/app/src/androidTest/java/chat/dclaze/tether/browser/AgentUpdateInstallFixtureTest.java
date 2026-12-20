package chat.dclaze.tether.browser;

import android.test.AndroidTestCase;
import java.io.File;

/** Optional on-device fixture: owner-approved replacement of this test APK, which may stop this process. */
public final class AgentUpdateInstallFixtureTest extends AndroidTestCase {
    public void testInstallNewerFixture() throws Exception {
        File candidate = new File(getContext().getFilesDir(), "agent-update-fixture.apk");
        assertTrue("Place a newer same-signer APK in the app's private files directory", candidate.isFile());
        assertTrue("Fixture needs Android install permission", getContext().getPackageManager().canRequestPackageInstalls());
        AgentSelfUpdate.setEnabled(getContext(), true);
        long version = TetherUpdates.versionCode(TetherUpdates.validateApk(getContext(), candidate));
        AgentSelfUpdate.install(getContext(), candidate, version);
    }
}
