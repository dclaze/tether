package chat.dclaze.tether.browser;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.provider.Settings;
import java.util.UUID;
import java.util.function.Consumer;

/** Foreground owner of a consented background attention connection, in the browser process. */
public final class AgentSessionService extends Service {
    private static final String RESUME_AFTER_UPDATE = "chat.dclaze.tether.RESUME_AFTER_UPDATE";
    private static AgentRendezvous owner;

    static void resumeAfterUpdate(Context context) {
        if (!context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE)
                .getBoolean("agentBackgroundAttention", false)
            || !Settings.canDrawOverlays(context) || !notificationsVisible(context)
            || new AgentPairingStore(context).read() == null) return;
        try {
            context.startForegroundService(new Intent(context, AgentSessionService.class).setAction(RESUME_AFTER_UPDATE));
        } catch (RuntimeException unavailable) {
            // A later user launch resumes an approved pairing if Android denies background start.
        }
    }
    private static String holdToken;
    private static Context application;
    private static AgentSessionService live;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Messenger jolt;
    private boolean bound;
    private boolean releasing;
    private boolean recovering;
    private int recoveryAttempts;
    private static final int REGISTER_REQUEST = -1;
    private int bindAttempts;
    private int requestId;
    private Consumer<Boolean> pending;
    private final Runnable restoreTimeout = () -> finishRestore(false);
    private final Runnable registrationTimeout = this::overlayUnavailable;
    private final Runnable retryOverlay = this::restartOverlay;
    private final Runnable bindRetry = this::bindOverlay;
    private final Runnable checkPermission = new Runnable() {
        @Override public void run() {
            if (live != AgentSessionService.this || owner == null || releasing) return;
            if (!Settings.canDrawOverlays(AgentSessionService.this)
                || !notificationsVisible(AgentSessionService.this)) owner.stop();
            else main.postDelayed(this, 2000);
        }
    };
    private final Messenger result = new Messenger(new Handler(Looper.getMainLooper(), message -> {
        if (message.sendingUid == android.os.Process.myUid() && message.what == JoltService.AGENT_RESULT) {
            if (message.arg2 == REGISTER_REQUEST && !releasing && owner != null) {
                main.removeCallbacks(registrationTimeout);
                if (message.arg1 != 1) overlayUnavailable();
                else if (recovering) {
                    recovering = false;
                    recoveryAttempts = 0;
                    owner.beginPairingResume();
                }
            } else if (message.arg2 == requestId) finishRestore(message.arg1 == 1);
        }
        return true;
    }));
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            jolt = new Messenger(binder);
            if (releasing) releaseHold();
            else if (!send(JoltService.REGISTER_AGENT, REGISTER_REQUEST) && owner != null) overlayUnavailable();
            else {
                main.removeCallbacks(registrationTimeout);
                main.postDelayed(registrationTimeout, 3000);
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            jolt = null;
            if (!releasing && owner != null) overlayUnavailable();
        }
        @Override public void onBindingDied(ComponentName name) { onServiceDisconnected(name); }
        @Override public void onNullBinding(ComponentName name) { onServiceDisconnected(name); }
    };

    static AgentRendezvous.BackgroundLifecycle backgroundLifecycle() {
        return new AgentRendezvous.BackgroundLifecycle() {
            @Override public boolean prepare(Activity activity, AgentRendezvous session) {
                return activity.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).getBoolean("agentBackgroundAttention", false)
                    && acquire(activity, session);
            }
            @Override public void attention(AgentRendezvous session, String type, String message, Consumer<Boolean> reply) {
                if (application == null) { reply.accept(false); return; }
                android.content.SharedPreferences settings = application.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE);
                if (!settings.getBoolean("agentBackgroundAttention", false)
                    || ("jolt_sound".equals(type) && !settings.getBoolean("joltSoundEnabled", true))) { reply.accept(false); return; }
                AgentSessionService.attention(session, type, message, reply);
            }
            @Override public boolean held(AgentRendezvous session) { return heldBy(session); }
            @Override public void release(AgentRendezvous session) { AgentSessionService.release(session); }
            @Override public void retryRevocation(Context context) { AgentRevocationJobService.schedule(context); }
            @Override public boolean notificationsVisible(Context context) { return AgentSessionService.notificationsVisible(context); }
        };
    }

    static boolean notificationsVisible(Context context) {
        return notificationsVisible(context, "agent-session", "jolt");
    }

    static boolean notificationsVisible(Context context, String... requiredChannels) {
        return context.getSystemService(NotificationManager.class).areNotificationsEnabled()
            && disabledNotificationChannel(context, requiredChannels) == null;
    }

    static String disabledNotificationChannel(Context context) { return disabledNotificationChannel(context, "agent-session", "jolt"); }

    private static String disabledNotificationChannel(Context context, String... requiredChannels) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        for (String channel : requiredChannels) {
            NotificationChannel existing = notifications.getNotificationChannel(channel);
            if (existing != null && existing.getImportance() == NotificationManager.IMPORTANCE_NONE) return channel;
        }
        return null;
    }

    static boolean acquire(Activity activity, AgentRendezvous session) {
        if (owner == session) return live == null || !live.recovering;
        if (owner != null || live != null || holdToken != null || !Settings.canDrawOverlays(activity)
            || !notificationsVisible(activity)) return false;
        owner = session;
        holdToken = UUID.randomUUID().toString();
        application = activity.getApplicationContext();
        try {
            activity.startForegroundService(new Intent(activity, JoltService.class)
                .setAction(JoltService.HOLD_AGENT).putExtra(JoltService.HOLD_TOKEN, holdToken));
            activity.startForegroundService(new Intent(activity, AgentSessionService.class));
            return true;
        } catch (RuntimeException unavailable) {
            release(session);
            return false;
        }
    }

    static boolean heldBy(AgentRendezvous session) { return owner == session && (live == null || !live.recovering); }

    static void attention(AgentRendezvous session, String type, String text, Consumer<Boolean> reply) {
        if (owner != session || live == null || live.jolt == null || !session.backgroundAllowed()
            || live.pending != null || live.recovering || !Settings.canDrawOverlays(live) || !notificationsVisible(live)) { reply.accept(false); return; }
        int operation;
        switch (type) {
            case "show_jolt": operation = JoltService.RESTORE_AGENT; break;
            case "jolt_message":
                if (!JoltPresentationCommand.validMessage(text)) { reply.accept(false); return; }
                operation = JoltService.AGENT_MESSAGE; break;
            case "jolt_react": operation = JoltService.AGENT_REACT; break;
            case "jolt_sound": operation = JoltService.AGENT_SOUND; break;
            default: reply.accept(false); return;
        }
        live.pending = reply;
        live.requestId++;
        if (!live.send(operation, live.requestId, operation == JoltService.AGENT_MESSAGE ? text : null)) { live.finishRestore(false); return; }
        live.main.postDelayed(live.restoreTimeout, 3000);
    }

    static void release(AgentRendezvous session) {
        if (owner != session) return;
        owner = null;
        if (live != null) live.releaseHold();
        else if (application != null) {
            application.stopService(new Intent(application, JoltService.class));
            application.stopService(new Intent(application, AgentSessionService.class));
            holdToken = null;
            application = null;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        live = this;
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel("agent-session", "Tether agent session", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 10, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 11, new Intent(this, AgentSessionService.class).setAction(JoltService.STOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification = new Notification.Builder(this, "agent-session")
            .setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("Tether agent attention active")
            .setContentText("Approved agent can direct Jolt attention. Stop to revoke and disconnect.")
            .setContentIntent(open).setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
        startForeground(42, notification);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (owner == null && intent != null && JoltService.STOP.equals(intent.getAction())) {
            AgentRendezvous restored = AgentRendezvous.restoreFromService(this, backgroundLifecycle());
            if (restored != null) restored.stopByOwner();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (owner == null && (intent == null || RESUME_AFTER_UPDATE.equals(intent.getAction()))) {
            AgentRendezvous restored = AgentRendezvous.restoreFromService(this, backgroundLifecycle());
            if (restored != null) {
                owner = restored;
                holdToken = UUID.randomUUID().toString();
                application = getApplicationContext();
                recovering = true;
                restartOverlay();
            }
        }
        if (owner == null) { stopSelf(); return START_NOT_STICKY; }
        if (intent != null && JoltService.STOP.equals(intent.getAction())) { owner.stopByOwner(); return START_NOT_STICKY; }
        bindOverlay();
        main.removeCallbacks(checkPermission);
        main.postDelayed(checkPermission, 2000);
        return START_STICKY;
    }

    private void bindOverlay() {
        if (live != this || owner == null || releasing || bound) return;
        try { bound = bindService(new Intent(this, JoltService.class), connection, 0); }
        catch (RuntimeException ignored) { bound = false; }
        if (!bound) {
            if (++bindAttempts >= 20) overlayUnavailable();
            else main.postDelayed(bindRetry, 100);
        } else {
            main.removeCallbacks(registrationTimeout);
            main.postDelayed(registrationTimeout, 3000);
        }
    }

    private void overlayUnavailable() {
        AgentRendezvous session = owner;
        if (session == null) return;
        if (!session.hasPairing() || !Settings.canDrawOverlays(this) || !notificationsVisible(this)) { session.stop(); return; }
        session.suspendService();
        recovering = true;
        finishRestore(false);
        main.removeCallbacks(registrationTimeout);
        main.removeCallbacks(retryOverlay);
        main.removeCallbacks(bindRetry);
        if (bound) { unbindService(connection); bound = false; }
        jolt = null;
        if (++recoveryAttempts > 5) {
            release(session);
            return;
        }
        main.postDelayed(retryOverlay, Math.min(8000, 500L << (recoveryAttempts - 1)));
    }

    private void restartOverlay() {
        if (live != AgentSessionService.this || owner == null || releasing) return;
        if (!Settings.canDrawOverlays(this) || !notificationsVisible(this)) { owner.stop(); return; }
        bindAttempts = 0;
        holdToken = UUID.randomUUID().toString();
        try {
            startForegroundService(new Intent(this, JoltService.class).setAction(JoltService.HOLD_AGENT)
                .putExtra(JoltService.HOLD_TOKEN, holdToken));
            bindOverlay();
        } catch (RuntimeException unavailable) { overlayUnavailable(); }
    }

    private boolean send(int operation, int request) { return send(operation, request, null); }

    private boolean send(int operation, int request, String text) {
        if (jolt == null || holdToken == null) return false;
        Message message = Message.obtain(null, operation, 0, request);
        Bundle data = new Bundle();
        data.putString(JoltService.HOLD_TOKEN, holdToken);
        if (text != null) data.putString("message", text);
        message.setData(data);
        message.replyTo = result;
        try { jolt.send(message); return true; }
        catch (RemoteException disconnected) { return false; }
    }

    private void finishRestore(boolean restored) {
        main.removeCallbacks(restoreTimeout);
        Consumer<Boolean> completion = pending;
        pending = null;
        if (completion != null) completion.accept(restored && owner != null);
    }

    private void releaseHold() {
        releasing = true;
        main.removeCallbacks(checkPermission);
        main.removeCallbacks(registrationTimeout);
        main.removeCallbacks(retryOverlay);
        main.removeCallbacks(bindRetry);
        finishRestore(false);
        if (!send(JoltService.RELEASE_AGENT, 0)) stopService(new Intent(this, JoltService.class));
        stopSelf();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (owner != null && !owner.hasPairing()) owner.stop();
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        AgentRendezvous session = owner;
        owner = null;
        if (session != null) {
            send(JoltService.RELEASE_AGENT, 0);
            if (session.hasPairing()) session.suspendService(); else session.stop();
        }
        main.removeCallbacks(checkPermission);
        main.removeCallbacks(registrationTimeout);
        main.removeCallbacks(retryOverlay);
        main.removeCallbacks(bindRetry);
        finishRestore(false);
        if (bound) unbindService(connection);
        live = null;
        holdToken = null;
        application = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
