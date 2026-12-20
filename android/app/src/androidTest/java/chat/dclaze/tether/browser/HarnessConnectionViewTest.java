package chat.dclaze.tether.browser;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.test.ActivityInstrumentationTestCase2;
import android.util.Base64;
import android.view.View;
import java.io.ByteArrayOutputStream;
import org.json.JSONObject;

@SuppressWarnings("deprecation")
public final class HarnessConnectionViewTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public HarnessConnectionViewTest() { super(MainActivity.class); }

    static JSONObject fixtureProfile() throws Exception {
        Bitmap supplied = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        supplied.eraseColor(Color.rgb(24, 121, 104));
        Canvas mascot = new Canvas(supplied);
        android.graphics.Paint ink = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        ink.setColor(Color.rgb(204, 249, 215));
        mascot.drawRoundRect(new android.graphics.RectF(10, 13, 54, 50), 12, 12, ink);
        ink.setColor(Color.rgb(24, 121, 104));
        mascot.drawRoundRect(new android.graphics.RectF(15, 19, 49, 43), 8, 8, ink);
        ink.setColor(Color.WHITE);
        mascot.drawCircle(24, 29, 3, ink);
        mascot.drawCircle(40, 29, 3, ink);
        ink.setStyle(android.graphics.Paint.Style.STROKE); ink.setStrokeWidth(1.5f);
        mascot.drawArc(new android.graphics.RectF(26, 32, 38, 39), 5, 170, false, ink);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        supplied.compress(Bitmap.CompressFormat.PNG, 100, output);
        String avatar = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP);
        return new JSONObject().put("name", "Demo harness").put("avatar", avatar);
    }

    public void testProfileValidationAndRenderedPath() throws Exception {
        JSONObject payload = fixtureProfile();
        String name = payload.getString("name");
        String key = AgentSignalCrypto.newKey(), room = "aaaaaaaaaaaaaaaaaaaaaa";
        long deadline = System.currentTimeMillis() + 60_000;
        AgentSignalCrypto.Sealed encrypted = AgentSignalCrypto.seal(key, room, deadline, "harness", payload.toString());
        JSONObject sealed = new JSONObject().put("iv", encrypted.iv).put("ciphertext", encrypted.ciphertext);
        HarnessProfile profile = HarnessProfile.read(sealed, key, room, deadline);
        assertNotNull(profile);
        assertEquals(name, profile.name);
        assertNotNull(profile.avatar);
        assertNull(HarnessProfile.read(sealed, key, "bbbbbbbbbbbbbbbbbbbbbb", deadline));
        HarnessProfile invalid = HarnessProfile.parse(new JSONObject().put("name", "Unsafe\u202E").put("avatar", "https://example.test/avatar.png"));
        assertEquals("Agent", invalid.name);
        assertNull(invalid.avatar);
        MainActivity activity = getActivity();
        getInstrumentation().runOnMainSync(() -> {
            HarnessConnectionView view = new HarnessConnectionView(activity);
            float density = activity.getResources().getDisplayMetrics().density;
            int width = Math.round(density * 320);
            for (String state : new String[]{"approval-pending", "connecting", "connected:unknown", "connected:direct", "connected:relay"}) {
                view.update(state, profile);
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                int height = view.getMeasuredHeight();
                view.layout(0, 0, width, height);
                Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                frame.eraseColor(Color.WHITE); view.draw(new Canvas(frame));
                assertEquals(Color.rgb(24, 121, 104), frame.getPixel(Math.round(width * .8f), Math.round(39 * density)));
                String description = view.getContentDescription().toString();
                assertTrue(description.contains(name));
                assertTrue(description.contains("identity not verified"));
                if (state.equals("approval-pending")) assertTrue(description.contains("Awaiting approval"));
                if (state.equals("connecting")) assertTrue(description.contains("Connecting"));
                if (state.endsWith("unknown")) assertTrue(description.contains("Path unknown"));
                if (state.endsWith("direct")) assertTrue(description.contains("Direct"));
                if (state.endsWith("relay")) assertTrue(description.contains("Internet relay"));
                try (java.io.FileOutputStream file = activity.openFileOutput("harness-" + state.replace(':', '-') + ".png", 0)) {
                    frame.compress(Bitmap.CompressFormat.PNG, 100, file);
                } catch (java.io.IOException exception) { throw new RuntimeException(exception); }
            }
        });
    }
}
