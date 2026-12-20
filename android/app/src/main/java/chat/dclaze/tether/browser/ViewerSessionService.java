package chat.dclaze.tether.browser;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/** Owns only admitted viewer transports/roster when the owner opts into background pause. */
public final class ViewerSessionService extends Service {
    private static final String STOP = "chat.dclaze.tether.browser.STOP_VIEWERS";
    private static final String CHANNEL = "viewer-session";
    private static final int NOTIFICATION_ID = 43;
    private static DirectViewerHost.Session owner;
    private static Context application;
    private static ViewerSessionService live;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable checkPermission = new Runnable() {
        @Override public void run() {
            if (owner == null) return;
            if (!notificationsAllowed(ViewerSessionService.this)) owner.stopAll();
            else main.postDelayed(this, 2000);
        }
    };

    static boolean notificationsAllowed(Context context) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = notifications.getNotificationChannel(CHANNEL);
        return (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
            && notifications.areNotificationsEnabled() && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    static DirectViewerHost.Session currentSession() { return owner; }
    static boolean heldBy(DirectViewerHost.Session session) { return owner == session; }

    static boolean acquire(Activity activity, DirectViewerHost.Session session) {
        if (owner == session) return notificationsAllowed(activity);
        if (owner != null || live != null || !notificationsAllowed(activity)) return false;
        owner = session;
        application = activity.getApplicationContext();
        try {
            activity.startForegroundService(new Intent(activity, ViewerSessionService.class));
            return true;
        } catch (RuntimeException unavailable) {
            owner = null; application = null;
            return false;
        }
    }

    static void refresh(DirectViewerHost.Session session) {
        if (owner == session && live != null) live.getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, live.notification());
    }

    static void release(DirectViewerHost.Session session) {
        if (owner != session) return;
        owner = null;
        Context context = application;
        application = null;
        if (live != null) live.stopSelf();
        else if (context != null) context.stopService(new Intent(context, ViewerSessionService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        live = this;
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL, "Tether viewers", NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION_ID, notification());
    }

    private Notification notification() {
        boolean paused = owner == null || owner.isPaused();
        PendingIntent open = PendingIntent.getActivity(this, 51, new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 52, new Intent(this, ViewerSessionService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(paused ? "Tether viewers paused" : "Tether viewers connected")
            .setContentText(paused ? "No frames or input while Tether is away. Stop disconnects viewers." : "Viewer access is active. Stop disconnects viewers.")
            .setOngoing(true).setContentIntent(open).setDeleteIntent(stop).addAction(new Notification.Action.Builder(null, "Stop viewers", stop).build()).build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (owner == null || intent == null) { stopSelf(); return START_NOT_STICKY; }
        if (STOP.equals(intent.getAction())) { owner.stopAll(); return START_NOT_STICKY; }
        if (!notificationsAllowed(this)) { owner.stopAll(); return START_NOT_STICKY; }
        main.removeCallbacks(checkPermission);
        main.postDelayed(checkPermission, 2000);
        return START_NOT_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (owner != null) owner.stopAll();
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        main.removeCallbacks(checkPermission);
        DirectViewerHost.Session retained = owner;
        owner = null; application = null;
        if (live == this) live = null;
        if (retained != null) retained.stopAll();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
