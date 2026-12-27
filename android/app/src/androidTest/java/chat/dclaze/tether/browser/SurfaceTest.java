package chat.dclaze.tether.browser;

import android.test.ActivityInstrumentationTestCase2;
import org.json.JSONObject;
import java.util.concurrent.atomic.AtomicReference;

@SuppressWarnings("deprecation")
public final class SurfaceTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public SurfaceTest() { super(MainActivity.class); }
    public void testOrderedAndBounded() throws Exception {
        SurfaceTransfer t = new SurfaceTransfer("a",1);
        JSONObject pkt = new JSONObject().put("part","abc").put("id","b").put("offset",0).put("last",true);
        assertFalse(t.add(pkt,1));
        pkt.put("id","a");
        assertFalse(t.add(pkt,2));
        assertTrue(t.add(pkt,1));
        assertFalse(t.add(pkt,1));
        assertEquals("abc",t.buffer.toString());
    }
    public void testScriptIsolation() throws Exception {
        MainActivity a = getActivity();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        getInstrumentation().runOnMainSync(() -> {
            try {
                JSONObject doc = new JSONObject().put("format","html").put("source","<b>Test</b>");
                LocalSurface preview = new LocalSurface(a,doc);
                assertFalse(preview.view.getSettings().getJavaScriptEnabled());
                assertTrue(preview.view.getSettings().getBlockNetworkLoads());
                assertFalse(preview.patch(doc));
                preview.view.destroy();
                doc.put("format","app").put("surface","test").put("source", new JSONObject().put("index.html","Hello").toString());
                LocalSurface app = new LocalSurface(a,doc);
                assertTrue(app.view.getSettings().getJavaScriptEnabled());
                assertFalse(app.view.getSettings().getAllowFileAccess());
                assertFalse(app.view.getSettings().getAllowContentAccess());
                assertFalse(app.origin.equals(preview.origin));
                app.view.destroy();
            } catch(Throwable t) {failure.set(t);}
        });
        if(failure.get()!=null) throw new AssertionError(failure.get());
    }
}
