package chat.dclaze.tether.browser;

import android.content.Context;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;

@SuppressWarnings("deprecation")
public final class AgentConnectionUiTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public AgentConnectionUiTest() { super(MainActivity.class); }

    public void testUnavailableSignalingDoesNotOpenLegacySharing() throws Exception {
        assertEquals("", BuildConfig.AGENT_SIGNALING_ORIGIN);
        getInstrumentation().getTargetContext().getSharedPreferences("MainActivity", Context.MODE_PRIVATE)
            .edit().putBoolean("joltPromptShown", true).apply();
        MainActivity activity = getActivity();
        getInstrumentation().runOnMainSync(() -> {
            Button button = findButton(activity.getWindow().getDecorView(), "Connect assistant");
            assertNotNull(button);
            assertTrue(button.performClick());
        });
        for (int attempt = 0; attempt < 40; attempt++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null && !root.findAccessibilityNodeInfosByText("Assistant connection is not available in this build yet.").isEmpty()) return;
            SystemClock.sleep(100);
        }
        fail("Missing unavailable-connection explanation");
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
