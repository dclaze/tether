package chat.dclaze.tether.browser;

import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

@SuppressWarnings("deprecation")
public final class AgentBackgroundEndToEndTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public AgentBackgroundEndToEndTest() { super(MainActivity.class); }

    public void testEnabledRestoresAfterHomeAndDismissal() throws Exception { exercise(true, false, true); }
    public void testEnabledNotificationStop() throws Exception { exercise(true, true, true); }
    public void testSessionBeyondTwoMinutes() throws Exception { exercise(false, false, true); }

    public void testSessionPausesOnHome() throws Exception { exercise(false, false, true); }
    public void testHomeWhileConnecting() throws Exception { exercise(false, false, true); }
    public void testAskWhileConnecting() throws Exception { exercise(false, false, false); }

    public void testAskEachTimeDisconnectsOnHome() throws Exception { exercise(true, false, false); }

    private void exercise(boolean enabled, boolean notificationStop, boolean grantSession) throws Exception {
        boolean background = enabled && grantSession;
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        Instrumentation instrumentation = getInstrumentation();
        Context context = instrumentation.getTargetContext();
        String pkg = context.getPackageName();
        File invitation = new File(context.getFilesDir(), "background-invitation.json");
        File pending = new File(context.getFilesDir(), "background-invitation.tmp");
        File ready = new File(context.getFilesDir(), "background-ready");
        File connected = new File(context.getFilesDir(), "background-connected");
        File restored = new File(context.getFilesDir(), "background-restored");
        File done = new File(context.getFilesDir(), "background-done");
        File acknowledged = new File(context.getFilesDir(), "background-acknowledged");
        for (File file : new File[]{invitation, pending, ready, restored, done, acknowledged, connected}) file.delete();

        context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
            .remove("agentAskEachTime").putBoolean("joltPromptShown", true).putBoolean("agentRestoreJolt", !enabled).putBoolean("agentBackgroundAttention", false)
            .putBoolean("keepSessionOnSwitch", !"testAskEachTimeDisconnectsOnHome".equals(getName()))
            .putBoolean("joltSoundEnabled", false).putLong("tetherUpdateLastCheck", System.currentTimeMillis()).commit();
        shell("appops set " + pkg + " SYSTEM_ALERT_WINDOW allow");
        context.getSharedPreferences("joltPlacement", Context.MODE_PRIVATE).edit().clear().commit();
        MainActivity activity = getActivity();
        AtomicBoolean floating = new AtomicBoolean(false);
        BroadcastReceiver state = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) { floating.set(intent.getBooleanExtra("active", false)); }
        };
        IntentFilter filter = new IntentFilter(JoltService.STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(state, filter, pkg + ".INTERNAL_STATE", null, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(state, filter, pkg + ".INTERNAL_STATE", null);
        try {
            instrumentation.runOnMainSync(() -> activity.startForegroundService(new Intent(activity, JoltService.class)));
            waitFor(() -> floating.get(), "Owner's Jolt overlay starts");
            ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            instrumentation.runOnMainSync(() -> {
                clipboard.clearPrimaryClip();
                Button button = findButton(activity.getWindow().getDecorView(), "+ Add agent");
                assertNotNull(button);
                button.performClick();
            });
            if (enabled) {
                click("Jolt settings");
                click("Allow restore");
                if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    click("Allow");
                    waitFor(() -> context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED, "Owner approved notification permission");
                }
                waitFor(() -> context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE)
                    .getBoolean("agentBackgroundAttention", false), "Owner enabled background attention through UI");
                instrumentation.runOnMainSync(() -> {
                    Button button = findButton(activity.getWindow().getDecorView(), "Invitation ready");
                    assertNotNull(button);
                    button.performClick();
                });
            }
            click("Copy invitation");
            waitFor(clipboard::hasPrimaryClip, "Invitation copied");
            try (FileOutputStream output = new FileOutputStream(pending)) {
                output.write(clipboard.getPrimaryClip().getItemAt(0).getText().toString().getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(pending.renameTo(invitation));
            assertGrantActionsVisible(context);
            if (grantSession) click("Ask each time");
            click("Connect");
            Field agentField = MainActivity.class.getDeclaredField("agent");
            agentField.setAccessible(true);
            AgentRendezvous agent = (AgentRendezvous) agentField.get(activity);
            Field stateField = MainActivity.class.getDeclaredField("agentState");
            stateField.setAccessible(true);
            boolean early = "testHomeWhileConnecting".equals(getName()) || "testAskWhileConnecting".equals(getName());
            if (early) {
                waitFor(() -> {
                    try { return "connecting".equals(stateField.get(activity)); }
                    catch (IllegalAccessException e) { throw new AssertionError(e); }
                }, "Approved and negotiating");
                shell("input keyevent KEYCODE_HOME");
                SystemClock.sleep(700);
                Field live = AgentRendezvous.class.getDeclaredField("currentState");
                live.setAccessible(true);
                assertFalse("Lost the approved negotiation on Home", "stopped".equals(live.get(agent)));
            } else waitFor(() -> {
                try { return ((String) stateField.get(activity)).startsWith("connected:"); }
                catch (IllegalAccessException e) { throw new AssertionError(e); }
            }, "Connected to external MCP");
            if (background) waitFor(agent::backgroundAllowed, "Foreground-service grant active");
            waitFor(connected::exists, "External MCP observed the connected session");

            if (!early) shell("input keyevent KEYCODE_HOME");
            SystemClock.sleep(1000);
            if (background) {
                android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
                float density = metrics.density;
                int fromX = (int)(metrics.widthPixels - 58 * density);
                int fromY = (int)(178 * density);
                int toX = metrics.widthPixels / 2, toY = (int)(metrics.heightPixels - 78 * density);
                shell("input swipe " + fromX + " " + fromY + " " + toX + " " + toY + " 700");
                waitFor(() -> !floating.get(), "Drag dismissal removes the overlay");
                assertTrue("Dismissal should preserve approved session", agent.backgroundAllowed());
            } else waitFor(() -> !agent.backgroundAllowed(), "No background grant");
            assertTrue(ready.createNewFile());
            if (!enabled) {
                waitFor(acknowledged::exists, "Agent confirmed background actions blocked");
                if ("testSessionBeyondTwoMinutes".equals(getName())) SystemClock.sleep(125_000);
                shell("am start -f 0x10020000 -n " + pkg + "/chat.dclaze.tether.browser.MainActivity");
                SystemClock.sleep(1000);
                assertTrue(restored.createNewFile());
                if (!grantSession) click("Allow once");
                waitFor(done::exists, "Agent verified foreground view");
                instrumentation.runOnMainSync(agent::stopByOwner);
                return;
            }
            if (background) {
                waitFor(floating::get, "MCP restore reattaches the actual overlay");
                assertTrue(agent.backgroundAllowed());
                assertTrue(restored.createNewFile());
                waitFor(acknowledged::exists, "MCP received overlay and message acknowledgements");
                waitForOverlayWindows(context, 2);
                // Return to Tether and recreate Activity without replacing the authenticated peer.
                shell("am start -f 0x10020000 -n " + pkg + "/chat.dclaze.tether.browser.MainActivity");
                SystemClock.sleep(500);
                Field messageField = MainActivity.class.getDeclaredField("agentMessage");
                messageField.setAccessible(true);
                android.widget.TextView message = (android.widget.TextView) messageField.get(activity);
                waitFor(() -> message.getText().toString().contains("Background fixture attention"), "Background attention message is retained for reply in Tether");
                instrumentation.runOnMainSync(activity::recreate);
                SystemClock.sleep(1000);
                assertTrue("Session survives activity recreation", agent.backgroundAllowed());
                if (notificationStop) {
                    android.app.NotificationManager notifications = context.getSystemService(android.app.NotificationManager.class);
                    android.app.PendingIntent stop = null;
                    for (android.service.notification.StatusBarNotification item : notifications.getActiveNotifications()) {
                        if (item.getId() != 42 || item.getNotification().actions == null) continue;
                        for (android.app.Notification.Action action : item.getNotification().actions) {
                            if ("Stop".contentEquals(action.title)) stop = action.actionIntent;
                        }
                    }
                    assertNotNull("Ongoing session notification exposes Stop", stop);
                    stop.send();
                } else instrumentation.runOnMainSync(agent::revokeBackgroundRestore);
                waitFor(() -> !agent.backgroundAllowed(), "Owner stop or revocation terminates background grant");
            }
            assertTrue(done.createNewFile());
        } finally {
            instrumentation.runOnMainSync(() -> {
                context.stopService(new Intent(context, AgentSessionService.class));
                context.stopService(new Intent(context, JoltService.class));
            });
            context.unregisterReceiver(state);
            context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit().putBoolean("agentRestoreJolt", false).putBoolean("agentBackgroundAttention", false).commit();
        }
    }

    private void waitForOverlayWindows(Context context, int expected) throws Exception {
        for (int attempt = 0; attempt < 60; attempt++) {
            android.os.ParcelFileDescriptor fd = getInstrumentation().getUiAutomation().executeShellCommand("dumpsys window windows");
            int count = 0;
            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(new android.os.ParcelFileDescriptor.AutoCloseInputStream(fd)))) {
                String line;
                while ((line = reader.readLine()) != null) if (line.contains("Window #") && line.contains("u0 " + context.getPackageName() + "}")) count++;
            }
            if (count == expected) return;
            SystemClock.sleep(100);
        }
        fail("Expected " + expected + " actual Jolt overlay windows");
    }

    private void shell(String command) throws Exception {
        try (android.os.ParcelFileDescriptor descriptor = getInstrumentation().getUiAutomation().executeShellCommand(command);
             java.io.InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            byte[] buffer = new byte[1024];
            while (in.read(buffer) >= 0) { }
        }
    }

    private void assertGrantActionsVisible(Context context) {
        waitFor(() -> {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root == null) return false;
            android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            for (String label : new String[]{"Deny", "Ask each time", "Connect"}) {
                boolean visible = false;
                for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(label)) {
                    if (node.getText() == null || !label.equalsIgnoreCase(node.getText().toString()) || !node.isVisibleToUser()) continue;
                    android.graphics.Rect rect = new android.graphics.Rect();
                    node.getBoundsInScreen(rect);
                    visible = !rect.isEmpty() && rect.left >= 0 && rect.right <= metrics.widthPixels
                        && rect.top >= 0 && rect.bottom <= metrics.heightPixels;
                    if (visible) break;
                }
                if (!visible) return false;
            }
            return true;
        }, "All approval choices visible without scrolling");
    }

    private void click(String text) throws Exception {
        waitFor(() -> {
            AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if (root == null) return false;
            for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(text)) {
                if (node.getText() != null && text.equalsIgnoreCase(node.getText().toString()) && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            return false;
        }, "Click " + text);
    }

    private void waitFor(java.util.function.BooleanSupplier condition, String reason) {
        long deadline = SystemClock.elapsedRealtime() + 45000;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(100);
        }
        fail(reason);
    }

    private static Button findButton(View view, String text) {
        if (view instanceof Button && text.contentEquals(((Button)view).getText())) return (Button)view;
        if (view instanceof ViewGroup) {
            ViewGroup children = (ViewGroup)view;
            for (int i = 0; i < children.getChildCount(); i++) {
                Button button = findButton(children.getChildAt(i), text);
                if (button != null) return button;
            }
        }
        return null;
    }
}
