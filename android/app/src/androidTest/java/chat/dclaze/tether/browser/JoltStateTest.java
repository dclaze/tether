package chat.dclaze.tether.browser;

import android.content.Intent;
import android.test.ActivityInstrumentationTestCase2;
import android.widget.Button;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the actual separate-process overlay and the home-screen state. */
@SuppressWarnings("deprecation")
public class JoltStateTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public JoltStateTest() { super(MainActivity.class); }

    public void testHomeTracksFloatingJolt() throws Exception {
        getInstrumentation().getUiAutomation().executeShellCommand(
            "appops set chat.dclaze.tether.browser.jolt2 SYSTEM_ALERT_WINDOW allow").close();
        MainActivity activity = getActivity();
        Field field = MainActivity.class.getDeclaredField("homeAction");
        field.setAccessible(true);
        Button button = (Button) field.get(activity);
        getInstrumentation().runOnMainSync(() -> activity.startForegroundService(new Intent(activity, JoltService.class)));
        awaitText(button, "Jolt is on");
        getInstrumentation().runOnMainSync(() -> activity.stopService(new Intent(activity, JoltService.class)));
        awaitText(button, "Make Jolt float");
    }

    private void awaitText(Button button, String expected) throws Exception {
        AtomicReference<String> actual = new AtomicReference<>();
        for (int i = 0; i < 60; i++) {
            getInstrumentation().runOnMainSync(() -> actual.set(button.getText().toString()));
            if (expected.equals(actual.get())) return;
            Thread.sleep(100);
        }
        assertEquals(expected, actual.get());
    }
}
