package chat.dclaze.tether.browser;

import android.content.Context;
import android.graphics.Rect;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.accessibility.AccessibilityNodeInfo;
import java.lang.reflect.Method;

@SuppressWarnings("deprecation")
public final class JoltPermissionDialogTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public JoltPermissionDialogTest() { super(MainActivity.class); }

    public void testCompactPermissionAndRecovery() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        getInstrumentation().getUiAutomation().executeShellCommand("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW ignore").close();
        String activityName = MainActivity.class.getName();
        String prefix = context.getPackageName() + ".";
        if (activityName.startsWith(prefix)) activityName = activityName.substring(prefix.length());
        context.getSharedPreferences(activityName, Context.MODE_PRIVATE).edit().putBoolean("joltPromptShown", true).commit();
        MainActivity activity = getActivity();
        try {
            Method request = MainActivity.class.getDeclaredMethod("requestJolt");
            request.setAccessible(true);
            getInstrumentation().runOnMainSync(() -> {
                try { request.invoke(activity); }
                catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            });
            AccessibilityNodeInfo title = find("Keep Jolt nearby?");
            assertNotNull(title);
            assertNotNull(find("Allow Jolt to float over other apps."));
            AccessibilityNodeInfo help = find("Help"), later = find("Later"), next = find("Continue");
            assertNotNull(help); assertNotNull(later); assertNotNull(next);
            Rect helpBounds = new Rect(), laterBounds = new Rect(), nextBounds = new Rect();
            help.getBoundsInScreen(helpBounds); later.getBoundsInScreen(laterBounds); next.getBoundsInScreen(nextBounds);
            assertFalse("Dialog actions must not overlap", Rect.intersects(helpBounds, laterBounds) || Rect.intersects(helpBounds, nextBounds) || Rect.intersects(laterBounds, nextBounds));
            assertEquals("Actions should fit on one row", helpBounds.centerY(), nextBounds.centerY());
            assertTrue(help.performAction(AccessibilityNodeInfo.ACTION_CLICK));
            assertNotNull(find("Permission blocked?"));
            assertNotNull(find("App settings"));
        } finally {
            getInstrumentation().getUiAutomation().executeShellCommand("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW default").close();
        }
    }

    private AccessibilityNodeInfo find(String text) {
        for (int attempt = 0; attempt < 50; attempt++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(text)) {
                if (node.getText() != null && text.equalsIgnoreCase(node.getText().toString())) return node;
            }
            SystemClock.sleep(100);
        }
        return null;
    }
}
