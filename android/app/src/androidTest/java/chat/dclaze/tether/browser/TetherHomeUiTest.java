package chat.dclaze.tether.browser;

import android.graphics.Rect;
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
        Button browse = (Button) field(activity, "browseWeb");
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
            assertFullyVisible(browse);
            browse.performClick();
        });
        waitForUrl(web, "https://tether.invalid/browser");
        getInstrumentation().runOnMainSync(() -> {
            assertTrue(address.isShown());
            assertFalse(browse.isShown());
            web.loadDataWithBaseURL("https://fixture.invalid/page", "<html>Browser fixture</html>", "text/html", "UTF-8", "https://fixture.invalid/page");
        });
        waitForUrl(web, "https://fixture.invalid/page");
        getInstrumentation().runOnMainSync(() -> {
            assertTrue(address.isShown());
            assertTrue(activity.showInteractiveContent("root = Card([text])\ntext = TextContent(\"Fixture decision\")", ignored -> {}));
            assertFalse(address.isShown());
            assertFalse(browse.isShown());
            ((LinearLayout) field(activity, "interactiveSurface")).getChildAt(0).performClick();
            assertTrue(address.isShown());
        });
        getInstrumentation().runOnMainSync(() -> activity.onBackPressed());
        waitForUrl(web, "https://tether.invalid/browser");
        getInstrumentation().runOnMainSync(() -> activity.onBackPressed());
        waitForUrl(web, "https://tether.invalid/");
        getInstrumentation().runOnMainSync(() -> {
            assertFalse(address.isShown());
            assertFullyVisible(browse);
            assertTrue(activity.showInteractiveContent("root = Card([text])\ntext = TextContent(\"Home decision\")", ignored -> {}));
            assertFalse(address.isShown());
            ((LinearLayout) field(activity, "interactiveSurface")).getChildAt(0).performClick();
            assertFalse(address.isShown());
            assertTrue(browse.isShown());
        });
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
        if (view instanceof Button && text.contentEquals(((Button) view).getText())) return view;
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
