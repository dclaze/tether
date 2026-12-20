package chat.dclaze.tether.browser;

import android.app.ActivityManager;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.ComponentName;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.ParcelFileDescriptor;
import android.os.Build;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.view.KeyEvent;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@SuppressWarnings("deprecation")
public class JoltPresentationInstrumentedTest extends InstrumentationTestCase {
    public void testUpdateIndicatorRendersAndClears() {
        Context context = getInstrumentation().getTargetContext();
        AtomicBoolean drawsUpdate = new AtomicBoolean(), clearsUpdate = new AtomicBoolean();
        getInstrumentation().runOnMainSync(() -> {
            JoltView jolt = new JoltView(context);
            try {
                Field material = JoltView.class.getDeclaredField("clayMaterial");
                material.setAccessible(true); material.set(jolt, null);
                Field motion = JoltView.class.getDeclaredField("motionAllowed");
                motion.setAccessible(true); motion.setBoolean(jolt, false);
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            int size = Math.round(96 * context.getResources().getDisplayMetrics().density);
            jolt.layout(0, 0, size, size);
            Bitmap normal = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Bitmap updating = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Bitmap restored = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            jolt.draw(new Canvas(normal));
            jolt.setUpdating(true); jolt.draw(new Canvas(updating));
            jolt.setUpdating(false); jolt.draw(new Canvas(restored));
            drawsUpdate.set(!normal.sameAs(updating));
            clearsUpdate.set(normal.sameAs(restored));
            JoltSpeechBubble bubble = new JoltSpeechBubble(context, JoltPrompt.REVIEW);
            assertTrue("the prompt should include the vetted question", bubble.getContentDescription().toString().contains("Ready to review?"));
        });
        assertTrue("updating must draw visible electricity with reduced motion", drawsUpdate.get());
        assertTrue("ending an update must remove the electricity", clearsUpdate.get());
    }

    public void testPrivatePromptAndExistingOverlayLifecycle() throws Exception {
        Instrumentation instrumentation = getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.getUiAutomation().executeShellCommand("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow").close();
        context.stopService(new Intent(context, JoltService.class));
        waitForRunning(context, false);
        waitForWindows(context, 0);
        JoltOverlayControl.showPrompt(context, JoltPrompt.REVIEW);
        JoltOverlayControl.showAgentMessage(context, "Private agent fixture");
        JoltOverlayControl.setUpdating(context, true);
        SystemClock.sleep(500);
        assertFalse("presentation calls must not start a dismissed overlay", running(context));
        waitForWindows(context, 0);

        MainActivity activity = (MainActivity) instrumentation.startActivitySync(
            new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            instrumentation.runOnMainSync(() -> activity.startForegroundService(new Intent(activity, JoltService.class)));
            waitForRunning(context, true);
            waitForWindows(context, 1);
            JoltOverlayControl.setUpdating(context, true);
            JoltOverlayControl.showPrompt(context, JoltPrompt.REVIEW);
            waitForWindows(context, 2);
            if (Build.VERSION.SDK_INT >= 34) {
                String denied = shellWithStderr("am startservice -n " + context.getPackageName() + "/" + JoltService.class.getName()
                    + " -a fake.external.JOLT --es text secret-token");
                assertTrue("an external shell must not start the private service: " + denied, denied.contains("not exported") || denied.contains("Permission Denial"));
            } else {
                assertFalse("the service must not be exported", context.getPackageManager().getServiceInfo(new ComponentName(context, JoltService.class), 0).exported);
            }
            int[] bubble = bubblePosition(context);
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME);
            waitForHome(context);
            shell("input tap " + (bubble[0] + bubble[2] / 2) + " " + (bubble[1] + Math.round(20 * context.getResources().getDisplayMetrics().density)));
            for (int attempt = 0; attempt < 50; attempt++) {
                if (focusedOnActivity(context)) break;
                SystemClock.sleep(100);
            }
            assertTrue("tapping the bubble must open tether", focusedOnActivity(context));
            waitForWindows(context, 1);
            JoltOverlayControl.showAgentMessage(context, "Private agent fixture");
            waitForWindows(context, 2);
            JoltOverlayControl.clearAgentMessage(context);
            waitForWindows(context, 1);
            JoltOverlayControl.showPrompt(context, JoltPrompt.CONTINUE);
            waitForWindows(context, 2);
            JoltOverlayControl.clearPrompt(context);
            JoltOverlayControl.setUpdating(context, false);
            waitForWindows(context, 1);
        } finally {
            context.stopService(new Intent(context, JoltService.class));
            activity.finish();
        }
    }

    private boolean running(Context context) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        return manager.getRunningServices(Integer.MAX_VALUE).stream().anyMatch(info ->
            JoltService.class.getName().equals(info.service.getClassName()) && info.foreground);
    }

    private void waitForRunning(Context context, boolean expected) {
        for (int attempt = 0; attempt < 50; attempt++) {
            if (running(context) == expected) return;
            SystemClock.sleep(100);
        }
        fail("Jolt service did not become " + (expected ? "active" : "stopped"));
    }

    private void waitForWindows(Context context, int expected) throws Exception {
        int lastCount = -1;
        StringBuilder lastWindows = new StringBuilder();
        for (int attempt = 0; attempt < 50; attempt++) {
            String windows = shell("dumpsys window windows");
            int count = 0;
            lastWindows.setLength(0);
            boolean owned = false;
            for (String line : windows.split("\n")) {
                if (line.contains("Window #")) {
                    owned = line.contains("u0 " + context.getPackageName() + "}");
                    if (owned) { count++; lastWindows.append(line).append('\n'); }
                }
                if (owned && line.contains("mAttrs=")) lastWindows.append(line).append('\n');
            }
            if (count == expected) return;
            lastCount = count;
            SystemClock.sleep(100);
        }
        fail("Expected " + expected + " Jolt overlay windows, found " + lastCount + ": " + lastWindows);
    }

    private int[] bubblePosition(Context context) throws Exception {
        int width = Math.min(Math.round(208 * context.getResources().getDisplayMetrics().density),
            context.getResources().getDisplayMetrics().widthPixels - Math.round(24 * context.getResources().getDisplayMetrics().density));
        Pattern attributes = Pattern.compile("mAttrs=\\{\\((-?\\d+),(-?\\d+)\\)\\((\\d+)x");
        boolean owned = false;
        for (String line : shell("dumpsys window windows").split("\n")) {
            if (line.contains("Window #")) owned = line.contains("u0 " + context.getPackageName() + "}");
            Matcher match = attributes.matcher(line);
            if (owned && match.find() && Integer.parseInt(match.group(3)) == width) {
                return new int[]{Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)), width};
            }
        }
        throw new AssertionError("Bubble window position was not found");
    }

    private boolean focusedOnActivity(Context context) throws Exception {
        for (String line : shell("dumpsys window").split("\n")) {
            if (line.contains("mCurrentFocus=") && line.contains(context.getPackageName() + "/" + MainActivity.class.getName())) return true;
        }
        return false;
    }

    private void waitForHome(Context context) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            for (String line : shell("dumpsys activity activities").split("\n")) {
                if (line.contains("topResumedActivity=") && !line.contains(context.getPackageName() + "/")) return;
            }
            SystemClock.sleep(100);
        }
        fail("Home did not become the top activity");
    }

    private String shell(String command) throws Exception {
        ParcelFileDescriptor descriptor = getInstrumentation().getUiAutomation().executeShellCommand(command);
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(descriptor)))) {
            String line;
            while ((line = reader.readLine()) != null) output.append(line).append('\n');
        }
        return output.toString();
    }

    private String shellWithStderr(String command) throws Exception {
        ParcelFileDescriptor[] streams = getInstrumentation().getUiAutomation().executeShellCommandRwe(command);
        streams[1].close();
        StringBuilder output = new StringBuilder();
        for (int index : new int[]{0, 2}) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(streams[index])))) {
                String line;
                while ((line = reader.readLine()) != null) output.append(line).append('\n');
            }
        }
        return output.toString();
    }
}
