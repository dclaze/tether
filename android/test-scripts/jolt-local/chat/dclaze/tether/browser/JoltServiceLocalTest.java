package chat.dclaze.tether.browser;

import android.app.ActivityManager;
import android.content.Intent;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Bundle;
import android.os.ResultReceiver;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowSettings;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, shadows = JoltElectricLocalTest.ShadowJoltCore.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class JoltServiceLocalTest {
    private static final class ServiceContext extends ContextWrapper {
        private final JoltService service;
        ServiceContext(Context base, JoltService service) { super(base); this.service = service; }
        @Override public Context getApplicationContext() { return this; }
        @Override public boolean bindService(Intent intent, ServiceConnection connection, int flags) {
            assertEquals(0, flags);
            new Handler(Looper.getMainLooper()).post(() -> connection.onServiceConnected(
                new ComponentName(this, JoltService.class), service.onBind(intent)));
            return true;
        }
        @Override public void unbindService(ServiceConnection connection) {}
    }

    @Test public void previewStateReportsAttachedAndBroadcastsTransitions() throws Exception {
        ShadowSettings.setCanDrawOverlays(true);
        Context context = RuntimeEnvironment.getApplication();
        List<Boolean> states = new ArrayList<>();
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ignored, Intent intent) { states.add(intent.getBooleanExtra("active", false)); }
        };
        context.registerReceiver(receiver, new IntentFilter(JoltService.STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED);
        ServiceController<JoltService> controller = Robolectric.buildService(JoltService.class).create();
        try {
            JoltService service = controller.get();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(List.of(true), states);
            AtomicInteger result = new AtomicInteger(-1);
            ResultReceiver reply = new ResultReceiver(new Handler(Looper.getMainLooper())) {
                @Override protected void onReceiveResult(int code, Bundle data) { result.set(code); }
            };
            service.onStartCommand(new Intent(context, JoltService.class).setAction(JoltService.QUERY_STATE).putExtra("stateReply", reply), 0, 1);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("an attached, authorized overlay must report active", 1, result.get());
        } finally {
            controller.destroy();
            shadowOf(Looper.getMainLooper()).idle();
            context.unregisterReceiver(receiver);
        }
        assertEquals(List.of(true, false), states);
    }

    @Test public void appControlReachesServiceAndBubbleOpensApp() throws Exception {
        ShadowSettings.setCanDrawOverlays(true);
        ServiceController<JoltService> controller = Robolectric.buildService(JoltService.class).create();
        JoltService service = controller.get();
        try {
            ServiceContext context = new ServiceContext(RuntimeEnvironment.getApplication(), service);
            ActivityManager.RunningServiceInfo info = new ActivityManager.RunningServiceInfo();
            info.service = new ComponentName(context, JoltService.class);
            info.foreground = true; info.activeSince = 100;
            shadowOf((ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE)).setServices(Collections.singletonList(info));
            JoltOverlayControl.setUpdating(context, true);
            JoltOverlayControl.showPrompt(context, JoltPrompt.SHARING_REVIEW);
            shadowOf(Looper.getMainLooper()).idle();
            JoltView jolt = (JoltView)read(service, "jolt");
            assertTrue((Boolean)read(jolt, "updating"));
            JoltSpeechBubble bubble = (JoltSpeechBubble)read(service, "speechBubble");
            assertNotNull(bubble);
            assertTrue(bubble.getContentDescription().toString().contains("Review sharing request?"));
            assertTrue(bubble.performClick());
            assertNull(read(service, "speechBubble"));
            Intent opened = shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
            assertEquals(MainActivity.class.getName(), opened.getComponent().getClassName());
            JoltOverlayControl.setUpdating(context, false);
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse((Boolean)read(jolt, "updating"));
        } finally {
            controller.destroy();
        }
    }

    @Test public void privateCommandsControlTheLiveService() throws Exception {
        ShadowSettings.setCanDrawOverlays(true);
        ServiceController<JoltService> controller = Robolectric.buildService(JoltService.class).create();
        JoltService service = controller.get();
        try {
            Messenger messenger = new Messenger(service.onBind(new Intent()));
            messenger.send(Message.obtain(null, JoltPresentationCommand.SET_UPDATING, 1, 0));
            messenger.send(Message.obtain(null, JoltPresentationCommand.SHOW_PROMPT, JoltPrompt.CONNECTION_REVIEW.code, 0));
            shadowOf(Looper.getMainLooper()).idle();
            JoltView jolt = (JoltView)read(service, "jolt");
            assertTrue((Boolean)read(jolt, "updating"));
            JoltSpeechBubble bubble = (JoltSpeechBubble)read(service, "speechBubble");
            assertNotNull(bubble);
            assertTrue(bubble.getContentDescription().toString().contains("Review connection request?"));
            messenger.send(Message.obtain(null, JoltPresentationCommand.CLEAR_PROMPT, 0, 0));
            messenger.send(Message.obtain(null, JoltPresentationCommand.SET_UPDATING, 0, 0));
            shadowOf(Looper.getMainLooper()).idle();
            assertNull(read(service, "speechBubble"));
            assertFalse((Boolean)read(jolt, "updating"));
        } finally {
            controller.destroy();
        }
    }

    @Test public void promptExpiresAfterTwelveSeconds() throws Exception {
        ShadowSettings.setCanDrawOverlays(true);
        ServiceController<JoltService> controller = Robolectric.buildService(JoltService.class).create();
        JoltService service = controller.get();
        try {
            Messenger messenger = new Messenger(service.onBind(new Intent()));
            messenger.send(Message.obtain(null, JoltPresentationCommand.SHOW_PROMPT, JoltPrompt.CONTINUE.code, 0));
            shadowOf(Looper.getMainLooper()).idle();
            assertNotNull(read(service, "speechBubble"));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11));
            assertNotNull(read(service, "speechBubble"));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            assertNull(read(service, "speechBubble"));
        } finally {
            controller.destroy();
        }
    }

    private Object read(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }
}
