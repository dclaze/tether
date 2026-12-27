package chat.dclaze.tether.browser;

import android.graphics.Rect;
import android.provider.Settings;
import android.content.Intent;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.webkit.WebView;

@SuppressWarnings("deprecation")
public final class TetherHomeUiTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public TetherHomeUiTest() { super(MainActivity.class); }

    public void testHomeBrowserAndPresentationModes() throws Exception {
        MainActivity activity = getActivity();
        EditText address = (EditText) field(activity, "address");
        Button menu = (Button) field(activity, "homeMenu");
        View jolt = (View) field(activity, "homeJolt");
        View connect = (View) field(activity, "connectAgent");
        View share = findButton(activity.getWindow().getDecorView(), "Share");
        WebView web = (WebView) field(activity, "web");
        getInstrumentation().waitForIdleSync();
        getInstrumentation().runOnMainSync(() -> {
            assertFalse(address.isShown());
            assertFullyVisible(jolt);
            assertFullyVisible(connect);
            assertFullyVisible(share);
            assertFullyVisible(menu);
            assertEquals("Share", share.getContentDescription().toString());
            assertEquals("Settings", menu.getContentDescription().toString());
            int target = Math.round(48 * activity.getResources().getDisplayMetrics().density);
            assertTrue(share.getWidth() >= target && share.getHeight() >= target);
            assertTrue(menu.getWidth() >= target && menu.getHeight() >= target);
            menu.performClick();
        });
        clickNode("Browse web");
        waitForUrl(web, "https://tether.invalid/browser");
        getInstrumentation().runOnMainSync(() -> {
            assertTrue(address.isShown());
            assertFalse(menu.isShown());
            assertFalse(share.isShown());
            assertEquals(0, ((View) share.getParent()).getHeight());
            web.loadDataWithBaseURL("https://fixture.invalid/page", "<html>Browser fixture</html>", "text/html", "UTF-8", "https://fixture.invalid/page");
        });
        waitForUrl(web, "https://fixture.invalid/page");
        getInstrumentation().runOnMainSync(() -> ((View) field(activity, "joltButton")).performClick());
        clickNode("Share");
        assertNotNull(findNode("Invite viewer"));
        clickNode("Cancel");
        getInstrumentation().runOnMainSync(() -> {
            assertTrue(address.isShown());
            assertTrue(activity.showInteractiveContent("root = Card([text])\ntext = TextContent(\"Fixture decision\")", ignored -> {}));
            assertFalse(address.isShown());
            assertFalse(menu.isShown());
            ((LinearLayout) field(activity, "interactiveSurface")).getChildAt(0).performClick();
            assertTrue(address.isShown());
        });
        getInstrumentation().runOnMainSync(() -> activity.onBackPressed());
        waitForUrl(web, "https://tether.invalid/browser");
        getInstrumentation().runOnMainSync(() -> activity.onBackPressed());
        waitForUrl(web, "https://tether.invalid/");
        getInstrumentation().runOnMainSync(() -> {
            assertFalse(address.isShown());
            assertFullyVisible(menu);
            assertTrue(activity.showInteractiveContent("root = Card([text])\ntext = TextContent(\"Home decision\")", ignored -> {}));
            assertFalse(address.isShown());
            ((LinearLayout) field(activity, "interactiveSurface")).getChildAt(0).performClick();
            assertFalse(address.isShown());
            assertTrue(menu.isShown());
        });
    }

    public void testJoltActionWithPermissionDeniedAndGranted() throws Exception {
        android.content.Context context = getInstrumentation().getTargetContext();
        context.getSharedPreferences(MainActivity.class.getName(), android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("joltSoundEnabled", true).putBoolean("agentBackgroundAttention", false).commit();
        setOverlayPermission(context, "ignore");
        MainActivity activity = getActivity();
        View menu = (View) field(activity, "homeMenu");
        View jolt = (View) field(activity, "homeJolt");
        try {
            AccessibilityNodeInfo later = findNode("Later");
            if (later != null) assertTrue(later.performAction(AccessibilityNodeInfo.ACTION_CLICK));
            getInstrumentation().waitForIdleSync();
            getInstrumentation().runOnMainSync(() -> {
                assertFalse(Settings.canDrawOverlays(activity));
                assertFullyVisible(menu);
                assertFullyVisible(jolt);
                menu.performClick();
            });
            clickNode("Jolt settings");
            assertSettingsOptions("Make Jolt float");
            clickNode("Make Jolt float");
            assertNotNull(findNode("Keep Jolt nearby?"));
            clickNode("Later");
            setOverlayPermission(context, "allow");
            assertTrue(Settings.canDrawOverlays(activity));
            getInstrumentation().runOnMainSync(jolt::performClick);
            assertSettingsOptions("Make Jolt float");
            clickNode("Make Jolt float");
            waitForJoltState(activity, true);
            getInstrumentation().runOnMainSync(jolt::performClick);
            assertSettingsOptions("Dismiss floating Jolt");
            clickNode("Dismiss floating Jolt");
            clickNode("Dismiss Jolt");
            waitForJoltState(activity, false);
            getInstrumentation().runOnMainSync(jolt::performClick);
            assertSettingsOptions("Make Jolt float");
            assertTrue(Settings.canDrawOverlays(activity));
            clickNode("Done");
        } finally {
            context.stopService(new Intent(context, JoltService.class));
            setOverlayPermission(context, "default");
        }
    }

    private void assertSettingsOptions(String floatLabel) {
        assertNotNull(findNode("Jolt settings"));
        for (String label : new String[]{floatLabel, "Jolt sounds on", "Try beep", "Background Jolt attention off", "Done"}) {
            AccessibilityNodeInfo node = findNode(label);
            assertNotNull(label, node);
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            assertTrue(label, node.isVisibleToUser() && !bounds.isEmpty());
        }
    }

    private void clickNode(String text) {
        AccessibilityNodeInfo node = findNode(text);
        assertNotNull(text, node);
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        assertFalse(text, bounds.isEmpty());
        long down = SystemClock.uptimeMillis();
        android.view.MotionEvent press = android.view.MotionEvent.obtain(down, down, android.view.MotionEvent.ACTION_DOWN, bounds.centerX(), bounds.centerY(), 0);
        android.view.MotionEvent release = android.view.MotionEvent.obtain(down, SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, bounds.centerX(), bounds.centerY(), 0);
        getInstrumentation().sendPointerSync(press);
        getInstrumentation().sendPointerSync(release);
        press.recycle();
        release.recycle();
        getInstrumentation().waitForIdleSync();
    }

    private void setOverlayPermission(android.content.Context context, String mode) throws Exception {
        try (java.io.InputStream output = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                getInstrumentation().getUiAutomation().executeShellCommand("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW " + mode))) {
            while (output.read() != -1) { }
        }
    }

    private AccessibilityNodeInfo findNode(String label) {
        for (int i = 0; i < 50; i++) {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root != null) {
                for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(label)) {
                    if (node.getText() != null && label.equalsIgnoreCase(node.getText().toString())) return node;
                }
            }
            SystemClock.sleep(100);
        }
        return null;
    }

    private void waitForJoltState(MainActivity activity, boolean active) {
        for (int i = 0; i < 50; i++) {
            java.util.concurrent.atomic.AtomicBoolean shown = new java.util.concurrent.atomic.AtomicBoolean();
            getInstrumentation().runOnMainSync(() -> shown.set((Boolean) field(activity, "joltActive")));
            if (shown.get() == active) {
                getInstrumentation().waitForIdleSync();
                return;
            }
            SystemClock.sleep(100);
        }
        fail("Jolt active state should be " + active);
    }

    private void waitForUrl(WebView web, String url) throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> current = new java.util.concurrent.atomic.AtomicReference<>();
        for (int i = 0; i < 50; i++) {
            getInstrumentation().runOnMainSync(() -> current.set(web.getUrl()));
            if (url.equals(current.get())) {
                getInstrumentation().waitForIdleSync();
                return;
            }
            Thread.sleep(100);
        }
        fail("Expected browser mode URL " + url + ", got " + current.get());
    }

    private static void assertFullyVisible(View view) {
        assertNotNull(view);
        Rect rect = new Rect();
        assertTrue(view.isShown() && view.getGlobalVisibleRect(rect));
        assertEquals(view.getWidth(), rect.width());
        assertEquals(view.getHeight(), rect.height());
    }

    private static View findButton(View view, String text) {
        if (view instanceof Button && (text.contentEquals(((Button) view).getText()) || text.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription()))) return view;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = findButton(group.getChildAt(i), text);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static Object field(MainActivity activity, String name) {
        try {
            java.lang.reflect.Field field = MainActivity.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(activity);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }
}
