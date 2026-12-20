package chat.dclaze.tether.browser;

import android.test.ActivityInstrumentationTestCase2;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.FrameLayout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@SuppressWarnings("deprecation")
public final class TetherOpenUIRenderTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public TetherOpenUIRenderTest() { super(MainActivity.class); }

    public void testOpenUiRendersAndSyntheticClickCannotSend() throws Exception {
        MainActivity activity = getActivity();
        AtomicReference<TetherOpenUI> renderer = new AtomicReference<>();
        AtomicReference<WebView> webView = new AtomicReference<>();
        AtomicInteger suggestions = new AtomicInteger();
        getInstrumentation().runOnMainSync(() -> {
            TetherOpenUI view = new TetherOpenUI(activity, text -> suggestions.incrementAndGet());
            renderer.set(view);
            webView.set((WebView) view.getView());
            activity.addContentView(view.getView(), new FrameLayout.LayoutParams(700, 700));
            view.render("root = Card([heading, text, buttons])\nheading = CardHeader(\"Trip\")\ntext = TextContent(\"Review the route\")\nbuttons = Buttons([button])\nbutton = Button(\"Explain\", @ToAssistant(\"Explain the route\"))", false);
        });
        WebView web = webView.get();
        try {
            String visible = "";
            for (int attempt = 0; attempt < 80; attempt++) {
                visible = evaluate(web, "document.body.innerText");
                if (visible.contains("Review the route") && visible.contains("Explain")) break;
                Thread.sleep(100);
            }
            assertTrue("OpenUI text and button must render", visible.contains("Review the route") && visible.contains("Explain"));
            evaluate(web, "document.querySelector('button')?.click(); true");
            getInstrumentation().waitForIdleSync();
            assertEquals("A synthetic click must not send a suggestion", 0, suggestions.get());
        } finally {
            getInstrumentation().runOnMainSync(() -> {
                if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
                renderer.get().destroy();
            });
        }
    }

    public void testActivityShowsAndClosesInteractiveContent() throws Exception {
        MainActivity activity = getActivity();
        AtomicReference<TetherOpenUI> renderer = new AtomicReference<>();
        AtomicReference<WebView> webView = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            activity.showInteractiveContent("root = Card([text])\ntext = TextContent(\"A message from your assistant\")", ignored -> {});
            try {
                java.lang.reflect.Field field = MainActivity.class.getDeclaredField("interactiveRenderer");
                field.setAccessible(true);
                renderer.set((TetherOpenUI) field.get(activity));
                if (renderer.get() != null) webView.set((WebView) renderer.get().getView());
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        assertNotNull("Activity must show the interactive renderer", webView.get());
        String visible = "";
        for (int attempt = 0; attempt < 80; attempt++) {
            visible = evaluate(webView.get(), "document.body.innerText");
            if (visible.contains("A message from your assistant")) break;
            Thread.sleep(100);
        }
        assertTrue("The activity must display the interactive content", visible.contains("A message from your assistant"));
        AtomicInteger renderedHeight = new AtomicInteger();
        getInstrumentation().runOnMainSync(() -> renderedHeight.set(webView.get().getHeight()));
        assertTrue("Interactive content must have usable vertical space", renderedHeight.get() >= 100 * activity.getResources().getDisplayMetrics().density);
        getInstrumentation().runOnMainSync(() -> {
            try {
                java.lang.reflect.Field field = MainActivity.class.getDeclaredField("interactiveSurface");
                field.setAccessible(true);
                ((ViewGroup) field.get(activity)).getChildAt(0).performClick();
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        assertNull("Close must remove the renderer", webView.get().getParent());
    }

    private String evaluate(WebView web, String script) throws Exception {
        AtomicReference<String> answer = new AtomicReference<>("");
        CountDownLatch complete = new CountDownLatch(1);
        getInstrumentation().runOnMainSync(() -> web.evaluateJavascript(script, value -> { answer.set(value); complete.countDown(); }));
        assertTrue(complete.await(3, TimeUnit.SECONDS));
        return answer.get();
    }
}
