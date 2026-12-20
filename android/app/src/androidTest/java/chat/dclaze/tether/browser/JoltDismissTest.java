package chat.dclaze.tether.browser;

import android.app.ActivityManager;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.test.InstrumentationTestCase;
import android.util.DisplayMetrics;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@SuppressWarnings("deprecation")
public class JoltDismissTest extends InstrumentationTestCase {
    public void testTargetHighlightAndFloatingContrastRender() {
        Context context = getInstrumentation().getTargetContext();
        AtomicInteger normalColor = new AtomicInteger(), highlightedColor = new AtomicInteger();
        AtomicInteger normalPixels = new AtomicInteger(), outlinedPixels = new AtomicInteger();
        getInstrumentation().runOnMainSync(() -> {
            float density = context.getResources().getDisplayMetrics().density;
            int width = Math.round(144 * density), height = Math.round(116 * density);
            Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            JoltDismissTarget target = new JoltDismissTarget(context);
            target.layout(0, 0, width, height);
            target.draw(new Canvas(image));
            normalColor.set(image.getPixel(width / 2, Math.round(20 * density)));
            target.setHighlighted(true);
            image.eraseColor(Color.TRANSPARENT);
            target.draw(new Canvas(image));
            highlightedColor.set(image.getPixel(width / 2, Math.round(20 * density)));

            int size = Math.round(96 * density);
            Bitmap joltImage = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            JoltView jolt = new JoltView(context);
            try {
                Field material = JoltView.class.getDeclaredField("clayMaterial");
                material.setAccessible(true);
                material.set(jolt, null);
                Field motion = JoltView.class.getDeclaredField("motionAllowed");
                motion.setAccessible(true);
                motion.setBoolean(jolt, false);
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
            jolt.layout(0, 0, size, size);
            jolt.draw(new Canvas(joltImage));
            normalPixels.set(visiblePixels(joltImage));
            joltImage.eraseColor(Color.TRANSPARENT);
            jolt.setFloatingContrast(true);
            jolt.draw(new Canvas(joltImage));
            outlinedPixels.set(visiblePixels(joltImage));
        });
        assertTrue("the target must be visible", Color.alpha(normalColor.get()) > 0);
        assertTrue("the target must visibly highlight when armed", normalColor.get() != highlightedColor.get());
        assertTrue("floating contrast must add a visible rim", outlinedPixels.get() > normalPixels.get());
    }

    public void testCancelOutsideDropAndCenterDrop() throws Exception {
        Instrumentation instrumentation = getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.getUiAutomation().executeShellCommand("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow").close();
        Intent activityIntent = new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        MainActivity activity = (MainActivity) instrumentation.startActivitySync(activityIntent);
        context.stopService(new Intent(context, JoltService.class));
        waitForService(context, false);
        CountDownLatch started = new CountDownLatch(1), stopped = new CountDownLatch(1);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ignored, Intent intent) {
                if (intent.getBooleanExtra("active", false)) started.countDown();
                else stopped.countDown();
            }
        };
        IntentFilter filter = new IntentFilter(JoltService.STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver, filter);
        try {
            instrumentation.runOnMainSync(() -> activity.startForegroundService(new Intent(activity, JoltService.class)));
            waitForService(context, true);
            assertTrue("the attached overlay must announce its active state", started.await(5, TimeUnit.SECONDS));
            CountDownLatch queryCompleted = new CountDownLatch(1);
            AtomicInteger queryResult = new AtomicInteger(-1);
            ResultReceiver reply = new ResultReceiver(new Handler(Looper.getMainLooper())) {
                @Override protected void onReceiveResult(int code, Bundle data) { queryResult.set(code); queryCompleted.countDown(); }
            };
            Parcel parcel = Parcel.obtain();
            reply.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            ResultReceiver crossProcessReply = ResultReceiver.CREATOR.createFromParcel(parcel);
            parcel.recycle();
            context.startService(new Intent(context, JoltService.class).setAction(JoltService.QUERY_STATE).putExtra("stateReply", crossProcessReply));
            assertTrue("the state query must respond", queryCompleted.await(5, TimeUnit.SECONDS));
            assertEquals("the attached overlay must report active", 1, queryResult.get());
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            float density = metrics.density;
            float startX = metrics.widthPixels - 58 * density, startY = 178 * density;
            float centerX = metrics.widthPixels / 2f, targetY = metrics.heightPixels - 78 * density;
            long down = SystemClock.uptimeMillis();
            send(instrumentation, down, MotionEvent.ACTION_DOWN, startX, startY);
            send(instrumentation, down, MotionEvent.ACTION_MOVE, centerX, targetY);
            send(instrumentation, down, MotionEvent.ACTION_CANCEL, centerX, targetY);
            assertTrue("a cancelled drag must leave Jolt running", running(context));

            down = SystemClock.uptimeMillis();
            send(instrumentation, down, MotionEvent.ACTION_DOWN, centerX, targetY);
            send(instrumentation, down, MotionEvent.ACTION_MOVE, centerX - 32 * density, targetY);
            send(instrumentation, down, MotionEvent.ACTION_MOVE, centerX, targetY);
            sendTwoPointers(instrumentation, down, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), centerX, targetY, density);
            sendTwoPointers(instrumentation, down, MotionEvent.ACTION_POINTER_UP, centerX, targetY, density);
            MotionEvent.PointerProperties remaining = new MotionEvent.PointerProperties();
            remaining.id = 1; remaining.toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords remainingCoords = new MotionEvent.PointerCoords();
            remainingCoords.x = centerX + 10 * density; remainingCoords.y = targetY;
            remainingCoords.pressure = 1; remainingCoords.size = 1;
            MotionEvent lastUp = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1,
                new MotionEvent.PointerProperties[]{remaining}, new MotionEvent.PointerCoords[]{remainingCoords},
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            inject(instrumentation, lastUp);
            assertTrue("lifting the active finger must cancel rather than dismiss", running(context));

            down = SystemClock.uptimeMillis();
            send(instrumentation, down, MotionEvent.ACTION_DOWN, centerX, targetY);
            send(instrumentation, down, MotionEvent.ACTION_MOVE, 100 * density, 250 * density);
            send(instrumentation, down, MotionEvent.ACTION_UP, 100 * density, 250 * density);
            assertTrue("dropping outside the target must leave Jolt running", running(context));

            down = SystemClock.uptimeMillis();
            send(instrumentation, down, MotionEvent.ACTION_DOWN, 100 * density, 250 * density);
            send(instrumentation, down, MotionEvent.ACTION_MOVE, centerX, targetY);
            send(instrumentation, down, MotionEvent.ACTION_UP, centerX, targetY);
            waitForService(context, false);
            assertTrue("dismissal must announce its inactive state", stopped.await(5, TimeUnit.SECONDS));
        } finally {
            context.stopService(new Intent(context, JoltService.class));
            context.unregisterReceiver(receiver);
            activity.finish();
        }
    }

    private void send(Instrumentation instrumentation, long down, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        inject(instrumentation, event);
    }

    private void sendTwoPointers(Instrumentation instrumentation, long down, int action, float x, float y, float density) {
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[2];
        for (int index = 0; index < 2; index++) {
            properties[index] = new MotionEvent.PointerProperties();
            properties[index].id = index; properties[index].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[index] = new MotionEvent.PointerCoords();
            coords[index].x = x + index * 10 * density; coords[index].y = y;
            coords[index].pressure = 1; coords[index].size = 1;
        }
        inject(instrumentation, MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 2, properties, coords,
            0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0));
    }

    private void inject(Instrumentation instrumentation, MotionEvent event) {
        assertTrue("touch event should be injected", instrumentation.getUiAutomation().injectInputEvent(event, true));
        event.recycle();
        instrumentation.waitForIdleSync();
        SystemClock.sleep(100);
    }

    private boolean running(Context context) {
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        return manager.getRunningServices(Integer.MAX_VALUE).stream().anyMatch(info ->
            JoltService.class.getName().equals(info.service.getClassName()) && info.foreground);
    }

    private int visiblePixels(Bitmap image) {
        int count = 0;
        for (int row = 0; row < image.getHeight(); row++) {
            for (int column = 0; column < image.getWidth(); column++) {
                if (Color.alpha(image.getPixel(column, row)) != 0) count++;
            }
        }
        return count;
    }

    private void waitForService(Context context, boolean expected) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            if (running(context) == expected) return;
            Thread.sleep(100);
        }
        fail("Jolt service did not become " + (expected ? "active" : "stopped"));
    }
}
