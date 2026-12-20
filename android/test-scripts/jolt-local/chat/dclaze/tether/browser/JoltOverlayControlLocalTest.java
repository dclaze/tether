package chat.dclaze.tether.browser;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class JoltOverlayControlLocalTest {
    private static final class TestContext extends ContextWrapper {
        ServiceConnection connection;
        Intent intent;
        int flags, bindings, unbindings;
        boolean running;

        TestContext(Context base) { super(base); }
        @Override public Context getApplicationContext() { return this; }
        @Override public boolean bindService(Intent intent, ServiceConnection connection, int flags) {
            this.intent = intent; this.connection = connection; this.flags = flags; bindings++;
            return running;
        }
        @Override public void unbindService(ServiceConnection connection) { assertSame(this.connection, connection); unbindings++; }
    }

    @Test public void operationsAreOrderedAndBindWithoutStartingService() {
        TestContext context = new TestContext(RuntimeEnvironment.getApplication());
        context.running = true;
        setRunningService(context, 100);
        JoltOverlayControl.setUpdating(context, true);
        JoltOverlayControl.showPrompt(context, JoltPrompt.REVIEW);
        JoltOverlayControl.clearPrompt(context);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, context.bindings);
        assertEquals(0, context.flags);
        assertEquals(JoltService.class.getName(), context.intent.getComponent().getClassName());
        List<String> received = new ArrayList<>();
        Messenger endpoint = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            received.add(message.what + ":" + message.arg1);
            return true;
        }));
        context.connection.onServiceConnected(new ComponentName(context, JoltService.class), endpoint.getBinder());
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of("1:1", "2:1", "3:0"), received);
        assertEquals(1, context.unbindings);
    }

    @Test public void absentServiceIsNotCreatedAndNullPromptIsRejected() {
        TestContext context = new TestContext(RuntimeEnvironment.getApplication());
        shadowOf((ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE)).setServices(Collections.emptyList());
        JoltOverlayControl.showPrompt(context, JoltPrompt.REVIEW);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(0, context.bindings);
        assertEquals(0, context.unbindings);
        assertThrows(IllegalArgumentException.class, () -> JoltOverlayControl.showPrompt(context, null));
    }

    @Test public void aRestartedServiceDoesNotReceiveAnOldPrompt() {
        TestContext context = new TestContext(RuntimeEnvironment.getApplication());
        context.running = true;
        setRunningService(context, 100);
        JoltOverlayControl.showPrompt(context, JoltPrompt.REVIEW);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, context.bindings);
        setRunningService(context, 200);
        List<Integer> received = new ArrayList<>();
        Messenger endpoint = new Messenger(new Handler(Looper.getMainLooper(), message -> { received.add(message.what); return true; }));
        context.connection.onServiceConnected(new ComponentName(context, JoltService.class), endpoint.getBinder());
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("a replacement service must not receive a stale prompt", received.isEmpty());
        assertEquals(1, context.unbindings);
    }

    private void setRunningService(Context context, long since) {
        ActivityManager.RunningServiceInfo info = new ActivityManager.RunningServiceInfo();
        info.service = new ComponentName(context, JoltService.class);
        info.foreground = true;
        info.activeSince = since;
        shadowOf((ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE)).setServices(Collections.singletonList(info));
    }
}
