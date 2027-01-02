package chat.dclaze.tether.browser;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/** Keep a rejoining transport visible until the owner returns. No page or overlay access. */
public final class UpdateResumeService extends Service {
    private static final String STOP = "tether.stopUpdateSession";
    private static UpdateResumeService live;
    private AgentRendezvous session;

    static void start(Context context) {
        if (!UpdateContinuation.pending(context) || !AgentSessionService.notificationsVisible(context, "agent-session")) return;
        try { context.startForegroundService(new Intent(context, UpdateResumeService.class)); }
        catch (RuntimeException unavailable) { /* Foreground launch can consume the same grant. */ }
    }

    static void release(AgentRendezvous owner) {
        if (live != null && live.session == owner) live.stopSelf();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            if (session != null) session.stopByOwner();
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("agent-session", "Tether agent session", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 48, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 49, new Intent(this, UpdateResumeService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        startForeground(48, new Notification.Builder(this, "agent-session")
            .setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("Resuming Tether after update")
            .setContentText("Page access is paused until you return.").setContentIntent(open)
            .setOngoing(true).addAction(new Notification.Action.Builder(null, "Disconnect", stop).build()).build());
        live = this;
        if (session == null) session = AgentRendezvous.resumeAfterUpdate(this);
        if (session == null) stopSelf();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        if (live == this) live = null;
        super.onDestroy();
    }
}
