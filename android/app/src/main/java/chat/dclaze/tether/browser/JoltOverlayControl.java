package chat.dclaze.tether.browser;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import java.util.ArrayDeque;

public final class JoltOverlayControl {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Client client;

    private JoltOverlayControl() {}

    public static void setUpdating(Context context, boolean updating) { send(context, JoltPresentationCommand.SET_UPDATING, updating ? 1 : 0); }
    public static void showPrompt(Context context, JoltPrompt prompt) {
        if (prompt == null) throw new IllegalArgumentException("prompt must not be null");
        send(context, JoltPresentationCommand.SHOW_PROMPT, prompt.code);
    }
    public static void showAgentMessage(Context context, String message) {
        if (!JoltPresentationCommand.validMessage(message)) throw new IllegalArgumentException("Invalid agent message");
        send(context, JoltPresentationCommand.SHOW_AGENT_MESSAGE, 0, message);
    }
    public static void clearAgentMessage(Context context) { send(context, JoltPresentationCommand.CLEAR_AGENT_MESSAGE, 0); }
    public static void react(Context context) { send(context, JoltPresentationCommand.REACT, 0); }
    public static void clearPrompt(Context context) { send(context, JoltPresentationCommand.CLEAR_PROMPT, 0); }

    private static void send(Context context, int operation, int value) { send(context, operation, value, null); }
    private static void send(Context context, int operation, int value, String message) {
        Context application = context.getApplicationContext();
        MAIN.post(() -> {
            if (client == null) client = new Client(application);
            client.enqueue(operation, value, message);
        });
    }

    private static long runningSince(Context context) {
        ActivityManager manager = (ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return -1;
        for (ActivityManager.RunningServiceInfo service : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (service.foreground && JoltService.class.getName().equals(service.service.getClassName())
                && context.getPackageName().equals(service.service.getPackageName())) return service.activeSince;
        }
        return -1;
    }

    static boolean isRunning(Context context) { return runningSince(context) >= 0; }

    private static final class Client implements ServiceConnection {
        private final Context context;
        private final ArrayDeque<Message> pending = new ArrayDeque<>();
        private boolean bound;
        private long serviceSince = -1;
        private final Runnable timeout = this::close;

        Client(Context context) { this.context = context; }

        void enqueue(int operation, int value, String text) {
            Message message = Message.obtain(null, operation, value, 0);
            if (text != null) { android.os.Bundle data = new android.os.Bundle(); data.putString("message", text); message.setData(data); }
            pending.add(message);
            if (bound) return;
            serviceSince = runningSince(context);
            if (serviceSince < 0) { close(); return; }
            try { bound = context.bindService(new Intent(context, JoltService.class), this, 0); }
            catch (SecurityException | IllegalStateException error) { bound = false; }
            if (bound) MAIN.postDelayed(timeout, 3000);
            else close();
        }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if (runningSince(context) != serviceSince) { close(); return; }
            Messenger messenger = new Messenger(binder);
            try { while (!pending.isEmpty()) messenger.send(pending.remove()); }
            catch (RemoteException ignored) { pending.clear(); }
            close();
        }

        @Override public void onServiceDisconnected(ComponentName name) { close(); }
        @Override public void onBindingDied(ComponentName name) { close(); }
        @Override public void onNullBinding(ComponentName name) { close(); }

        private void close() {
            MAIN.removeCallbacks(timeout);
            pending.clear();
            if (bound) { context.unbindService(this); bound = false; }
            if (client == this) client = null;
        }
    }
}
