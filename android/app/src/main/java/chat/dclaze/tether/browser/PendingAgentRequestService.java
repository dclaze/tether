package chat.dclaze.tether.browser;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

/** Keeps a user-created, unapproved invitation alive only until its original deadline. */
public final class PendingAgentRequestService extends Service {
    private static final String WAIT_CHANNEL = "agent-invitation-wait";
    private static final String ALERT_CHANNEL = "agent-invitation-alert";
    private static final int WAIT_ID = 44, ALERT_ID = 45;
    private static AgentRendezvous owner;
    private static PendingAgentRequestService live;
    private static boolean joltPrepared;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expiry = new Runnable() {
        @Override public void run() {
            AgentRendezvous current = owner;
            if (current != null && current.hasPendingInvitation()) {
                main.postDelayed(this, Math.max(1, current.pendingInvitationDeadline() - System.currentTimeMillis()));
            } else {
                if (current != null) current.expirePendingInvitation();
                stopSelf();
            }
        }
    };
    private boolean alerted;

    static boolean start(Activity activity, AgentRendezvous session) {
        if (activity == null || !session.hasPendingInvitation()) return false;
        owner = session;
        joltPrepared = false;
        try {
            // Both services are started while the Activity is visible; Android can
            // prohibit starting a new foreground service after the app backgrounds.
            activity.startForegroundService(new Intent(activity, PendingAgentRequestService.class));
        } catch (RuntimeException unavailable) {
            owner = null;
            return false;
        }
        if (Settings.canDrawOverlays(activity)) {
            try {
                activity.startForegroundService(new Intent(activity, JoltService.class).setAction(JoltService.PREPARE_PENDING_AGENT)
                    .putExtra(JoltService.PENDING_AGENT_DEADLINE, session.pendingInvitationDeadline()));
                joltPrepared = true;
            }
            catch (RuntimeException unavailable) { /* notification remains a fallback */ }
        }
        return true;
    }

    static boolean joltPreparationStarted(AgentRendezvous session) { return owner == session && joltPrepared; }

    static void alert(AgentRendezvous session) {
        if (owner == session && live != null) live.showAlert();
    }

    static void clearAlert(AgentRendezvous session) {
        if (owner == session && live != null) {
            live.getSystemService(NotificationManager.class).cancel(ALERT_ID);
            live.alerted = false;
            try { live.startService(new Intent(live, JoltService.class).setAction(JoltService.HIDE_PENDING_AGENT)); }
            catch (RuntimeException unavailable) { }
        }
    }

    static void release(AgentRendezvous session) {
        if (owner != session) return;
        owner = null;
        if (live != null) live.stopSelf();
    }

    private PendingIntent openTether() {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 44, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override public void onCreate() {
        super.onCreate();
        live = this;
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(WAIT_CHANNEL, "Assistant invitation", NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel(ALERT_CHANNEL, "Assistant connection requests", NotificationManager.IMPORTANCE_HIGH));
        Notification waiting = new Notification.Builder(this, WAIT_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("Waiting for your assistant")
            .setContentText("Tap to return to Tether.")
            .setContentIntent(openTether()).setOngoing(true).build();
        startForeground(WAIT_ID, waiting);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (owner == null || !owner.hasPendingInvitation())
            owner = AgentRendezvous.restorePendingFromService(this, AgentSessionService.backgroundLifecycle());
        if (owner == null || !owner.hasPendingInvitation()) { stopSelf(); return START_NOT_STICKY; }
        main.removeCallbacks(expiry);
        main.postDelayed(expiry, Math.max(0, owner.pendingInvitationDeadline() - System.currentTimeMillis()));
        if (owner.pendingNeedsBackgroundAlert()) showAlert();
        return START_STICKY;
    }

    private void showAlert() {
        if (alerted || owner == null || !owner.hasPendingInvitation()) return;
        alerted = true;
        Notification alert = new Notification.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Your assistant wants to connect")
            .setContentText("Tap to review the request in Tether.")
            .setContentIntent(openTether()).setAutoCancel(true)
            .setTimeoutAfter(Math.max(1, owner.pendingInvitationDeadline() - System.currentTimeMillis()))
            .build();
        try { getSystemService(NotificationManager.class).notify(ALERT_ID, alert); }
        catch (RuntimeException unavailable) { /* Overlay may still be available. */ }
        if (Settings.canDrawOverlays(this)) {
            try { startService(new Intent(this, JoltService.class).setAction(JoltService.SHOW_PENDING_AGENT)); }
            catch (RuntimeException unavailable) { /* The notification remains the fallback. */ }
        }
    }

    @Override public void onDestroy() {
        main.removeCallbacks(expiry);
        getSystemService(NotificationManager.class).cancel(ALERT_ID);
        try { startService(new Intent(this, JoltService.class).setAction(JoltService.CLEAR_PENDING_AGENT)); }
        catch (RuntimeException ignored) { }
        if (live == this) { live = null; owner = null; }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
