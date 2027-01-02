package chat.dclaze.tether.browser;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.test.ActivityInstrumentationTestCase2;
import android.util.Base64;
import android.view.View;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import android.os.SystemClock;
import android.content.Context;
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
        return new JSONObject().put("name", "Demo harness").put("avatar", avatar).put("sessionId", "01a294d0-dca4-71a1-8a8a-5c70447cd158");
    }


    public void testAgentActivityAnimatesVisibleConnectedJolt() throws Exception {
        getInstrumentation().getTargetContext().getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE)
            .edit().putBoolean("joltPromptShown", true).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
        MainActivity activity = getActivity();
        getInstrumentation().runOnMainSync(() -> {
            try {
                Field state = MainActivity.class.getDeclaredField("agentState");
                state.setAccessible(true);
                state.set(activity, "connected:direct:session");
                Method update = MainActivity.class.getDeclaredMethod("updateHarnessConnection");
                update.setAccessible(true);
                update.invoke(activity);
                Field home = MainActivity.class.getDeclaredField("homeJolt");
                home.setAccessible(true);
                Field connection = MainActivity.class.getDeclaredField("harnessConnection");
                connection.setAccessible(true);
                HarnessConnectionView visible = (HarnessConnectionView) connection.get(activity);
                assertTrue(visible.isShown());
                assertFalse(((JoltView) home.get(activity)).isShown());
                Field mascot = HarnessConnectionView.class.getDeclaredField("jolt");
                mascot.setAccessible(true);
                JoltView jolt = (JoltView) mascot.get(visible);
                Field animation = JoltView.class.getDeclaredField("animateUntil");
                animation.setAccessible(true);
                Field motion = JoltView.class.getDeclaredField("motionAllowed");
                motion.setAccessible(true);
                motion.setBoolean(jolt, true);
                Method action = MainActivity.class.getDeclaredMethod("canvasAction", String.class, String.class);
                action.setAccessible(true);
                for (String type : new String[]{"jolt_react", "jolt_message"}) {
                    animation.setLong(jolt, 0);
                    jolt.layout(0, 0, 144, 144);
                    Bitmap still = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888);
                    jolt.draw(new Canvas(still));
                    assertTrue((Boolean) action.invoke(activity, type, "Synthetic reaction"));
                    assertTrue(type + " starts the visible mascot animation", animation.getLong(jolt) > SystemClock.uptimeMillis());
                    Bitmap active = Bitmap.createBitmap(144, 144, Bitmap.Config.ARGB_8888);
                    jolt.draw(new Canvas(active));
                    assertFalse(type + " renders a different mascot frame", still.sameAs(active));
                }
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        });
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
                view.setActive(true);
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                int height = view.getMeasuredHeight();
                view.layout(0, 0, width, height);
                Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                frame.eraseColor(Color.WHITE); view.draw(new Canvas(frame));
                boolean compact = state.startsWith("connected:");
                int x = compact ? Math.round(54 * density * .8f) : Math.round(width * .8f);
                int y = compact ? Math.round(54 * density * .78f) : Math.round(39 * density);
                assertEquals(Color.rgb(24, 121, 104), frame.getPixel(x,y));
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

    public void testSessionReturnVisibleOnlyAfterConnection() throws Exception {
        String url = "codex://threads/01a294d0-dca4-71a1-8a8a-5c70447cd158";
        HarnessProfile profile = HarnessProfile.parse(new JSONObject().put("name", "Codex").put("sessionUrl", url));
        assertEquals(url, profile.sessionUrl);
        assertEquals("01a294d0-dca4-71a1-8a8a-5c70447cd158", profile.sessionId);
        assertNull(HarnessProfile.parse(new JSONObject().put("sessionId", "bad-id")).sessionId);
        assertEquals("01a294d0-dca4-71a1-8a8a-5c70447cd158", HarnessProfile.parse(new JSONObject().put("sessionId", "01a294d0-dca4-71a1-8a8a-5c70447cd158")).sessionId);
        assertNull(HarnessProfile.sessionUrl(url + "?token=secret"));
        assertNull(HarnessProfile.sessionUrl("CODEX://threads/01a294d0-dca4-71a1-8a8a-5c70447cd158"));
        assertNull(HarnessProfile.sessionUrl("https://chatgpt.com.evil.test/c/01a294d0-dca4-71a1-8a8a-5c70447cd158"));
        assertNull(HarnessProfile.sessionUrl("file:///tmp/secret"));
        MainActivity activity = getActivity();
        getInstrumentation().runOnMainSync(() -> {
            try {
                HarnessConnectionView view = new HarnessConnectionView(activity);
                Field field = HarnessConnectionView.class.getDeclaredField("returnToSession");
                field.setAccessible(true);
                View action = (View) field.get(view);
                view.update("approval-pending", profile);
                Field sessionField = HarnessConnectionView.class.getDeclaredField("sessionIdText");
                sessionField.setAccessible(true);
                android.widget.TextView sessionLabel = (android.widget.TextView) sessionField.get(view);
                assertEquals("Session ID: 01a294d0-dca4-71a1-8a8a-5c70447cd158", sessionLabel.getText().toString());
                assertTrue(view.getContentDescription().toString().contains("Session ID: 01a294d0-dca4-71a1-8a8a-5c70447cd158"));
                assertEquals(View.GONE, action.getVisibility());
                view.update("connected:direct", profile);
                Field connectedField = HarnessConnectionView.class.getDeclaredField("connectedSessionIdText");
                connectedField.setAccessible(true);
                android.widget.TextView connectedLabel = (android.widget.TextView) connectedField.get(view);
                assertEquals(View.VISIBLE, connectedLabel.getVisibility());
                assertEquals("Session ID: 01a294d0-dca4-71a1-8a8a-5c70447cd158", connectedLabel.getText().toString());
                assertEquals(View.VISIBLE, action.getVisibility());
                assertTrue(((android.widget.TextView) action).getMinHeight() >= Math.round(48 * activity.getResources().getDisplayMetrics().density));
                view.update("stopped", profile);
                assertEquals(View.GONE, action.getVisibility());
                view.update("connected:direct", null);
                assertEquals("Session ID unavailable", sessionLabel.getText().toString());
                assertTrue(view.getContentDescription().toString().contains("Session ID unavailable"));
                assertEquals(View.GONE, action.getVisibility());
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        });
    }
}
