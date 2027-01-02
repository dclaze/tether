package chat.dclaze.tether.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/** Owner-opted-in self-update. Android retains final authority over installation. */
public final class AgentSelfUpdate extends BroadcastReceiver {
    private static final String ACTION_RESULT = "chat.dclaze.tether.UPDATE_RESULT";
    private static final String CHANNEL = "tether-updates";
    private static final int NOTIFICATION_ID = 43;
    private static final String ALLOWED = "enabled";
    private static PendingIntent pendingApproval;

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("agent-self-update", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context) {
        return preferences(context).getBoolean(ALLOWED, false);
    }

    static synchronized void record(Context context, String state, long target, int sessionId) {
        SharedPreferences.Editor edit = preferences(context).edit().putString("state", state).putLong("target", target)
            .putInt("session", sessionId);
        if ("installing".equals(state)) edit.remove("cancelApproval");
        edit.commit();
    }

    /** A saved version is only installed when the package manager reports that version. */
    static synchronized JSONObject status(Context context) {
        JSONObject data = new JSONObject();
        try {
            long installed = TetherUpdates.versionCode(TetherUpdates.installedPackage(context));
            SharedPreferences prefs = preferences(context);
            long target = prefs.getLong("target", -1);
            String state = prefs.getString("state", "idle");
            int session = prefs.getInt("session", -1);
            if ("checking".equals(state) && !TetherUpdates.checkInProgress()) state = "interrupted";
            if (target > 0 && installed >= target) {
                if (!"installed".equals(state)) {
                    state = "installed";
                    record(context, state, target, -1);
                }
            } else if (session >= 0 && !"cancelled".equals(state) && !"unresolved".equals(state)
                && context.getPackageManager().getPackageInstaller().getSessionInfo(session) == null) {
                // The session may disappear before package readback or a terminal receipt.
                state = "unresolved";
                record(context, state, target, session);
            }
            data.put("enabled", enabled(context)).put("installedVersionCode", installed)
                .put("state", state).put("targetVersionCode", target)
                .put("installPermission", context.getPackageManager().canRequestPackageInstalls());
        } catch (Exception unavailable) { }
        return data;
    }

    static boolean inProgress(Context context) {
        String state = status(context).optString("state");
        if ("installing".equals(state) || "approval_required".equals(state)) return true;
        int id = preferences(context).getInt("session", -1);
        return "unresolved".equals(state) && id >= 0
            && context.getPackageManager().getPackageInstaller().getSessionInfo(id) != null;
    }

    static void settings(Activity activity) {
        boolean enabled = enabled(activity);
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle("Agent updates")
            .setMessage("Allow connected agents with session control to download and install newer, signed Tether previews from the official release repository? Android may require you to approve installation. Disable this anytime here.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton(enabled ? "Disable" : "Allow updates", (ignored, which) -> {
                setEnabled(activity, !enabled);
                if (!enabled && !activity.getPackageManager().canRequestPackageInstalls()) {
                    activity.startActivity(permissionIntent(activity));
                }
            });
        if (enabled && "approval_required".equals(status(activity).optString("state"))) {
            if (pendingApproval != null) {
                dialog.setNeutralButton("Approve install", (ignored, which) -> {
                    try { pendingApproval.send(); } catch (PendingIntent.CanceledException unavailable) { }
                });
            } else {
                dialog.setNeutralButton("Cancel pending update", (ignored, which) -> cancelPending(activity));
            }
        } else if (enabled && !activity.getPackageManager().canRequestPackageInstalls()) {
            dialog.setNeutralButton("Install permission", (ignored, which) -> activity.startActivity(permissionIntent(activity)));
        }
        dialog.show();
    }

    static synchronized void setEnabled(Context context, boolean value) {
        if (!value) UpdateContinuation.clear(context);
        preferences(context).edit().putBoolean(ALLOWED, value).commit();
        if (!value) {
            String state = preferences(context).getString("state", "idle");
            if ("installing".equals(state) || "approval_required".equals(state) || "unresolved".equals(state)) {
                cancelPending(context);
            } else {
                // Retain any terminal installation receipt and its target after opt-out.
                notificationManager(context).cancel(NOTIFICATION_ID);
            }
        }
    }

    static synchronized void cancelOnRevocation(Context context) {
        UpdateContinuation.clear(context);
        String state = preferences(context).getString("state", "idle");
        if ("approval_required".equals(state)
            || ("unresolved".equals(state) && preferences(context).getInt("session", -1) >= 0)) {
            cancelPending(context);
        } else if ("installing".equals(state)) {
            // The OS may already be replacing the package. Do not claim cancellation,
            // but refuse any intervening pending-user-action callback.
            preferences(context).edit().putBoolean("cancelApproval", true).commit();
        }
    }

    private static void cancelPending(Context context) {
        cancelPending(context, context.getPackageManager().getPackageInstaller()::abandonSession);
    }

    // Injectable abandon operation for testing the race where an OS commit wins.
    static synchronized void cancelPending(Context context, IntConsumer abandon) {
        UpdateContinuation.clear(context);
        SharedPreferences prefs = preferences(context);
        int id = prefs.getInt("session", -1);
        long target = prefs.getLong("target", -1);
        String previousState = prefs.getString("state", "idle");
        prefs.edit().putBoolean("cancelApproval", true).commit();
        if (pendingApproval != null) pendingApproval.cancel();
        pendingApproval = null;
        notificationManager(context).cancel(NOTIFICATION_ID);
        if (id >= 0) {
            try {
                abandon.accept(id);
                // An installing session may have moved beyond the abandon point before
                // that call returned. Await its receipt or installed-version readback.
                record(context, "approval_required".equals(previousState) ? "cancelled" : "unresolved", target, id);
            } catch (RuntimeException alreadyFinished) {
                // Keep correlating this session's receipt and independently verify
                // the installed version: Android may already have accepted the update.
                record(context, "unresolved", target, id);
            }
        }
        status(context);
    }

    static Intent permissionIntent(Context context) {
        return new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.getPackageName()));
    }

    static void permissionRequired(Context context) {
        record(context, "install_permission_required", -1, -1);
        PendingIntent open = PendingIntent.getActivity(context, 0, permissionIntent(context),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        notifyOwner(context, "Tether updates need install permission", "Tap to review Android's install permission.", open);
    }

    static void install(Context context, File apk, long version, BooleanSupplier authorized) throws Exception {
        install(context, apk, version, authorized, null);
    }

    static void install(Context context, File apk, long version, BooleanSupplier authorized, UpdateContinuation resume) throws Exception {
        // Revalidate immediately before sending the archive to the package installer.
        if (TetherUpdates.versionCode(TetherUpdates.validateApk(context, apk)) != version
            || version <= TetherUpdates.versionCode(TetherUpdates.installedPackage(context))) {
            throw new SecurityException("Update is no longer newer");
        }
        PackageInstaller installer = context.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());
        params.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        int id = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(id);
             FileInputStream input = new FileInputStream(apk)) {
            try (OutputStream output = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                session.fsync(output);
            }
            if (resume != null) resume.prepare(version);
            // Serialize the final authorization check with AgentPeer's main-thread
            // connection lifecycle so an expired or revoked session cannot commit.
            FutureTask<Boolean> commit = new FutureTask<>(() -> {
                synchronized (AgentSelfUpdate.class) {
                    if (!enabled(context) || !authorized.getAsBoolean()) {
                        record(context, "cancelled", -1, -1);
                        return false;
                    }
                    if (!context.getPackageManager().canRequestPackageInstalls()) {
                        permissionRequired(context);
                        return false;
                    }
                    Intent receipt = new Intent(context, AgentSelfUpdate.class).setAction(ACTION_RESULT);
                    PendingIntent callback = PendingIntent.getBroadcast(context, id, receipt,
                        PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
                    if (resume != null && !resume.arm()) throw new IllegalStateException("Cannot retain session");
                    record(context, "installing", version, id);
                    session.commit(callback.getIntentSender());
                    return true;
                }
            });
            if (Looper.myLooper() == Looper.getMainLooper()) commit.run();
            else new Handler(Looper.getMainLooper()).post(commit);
            try { committed = commit.get(); }
            catch (InterruptedException interrupted) {
                commit.cancel(false);
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        } finally {
            if (!committed) {
                if (resume != null) resume.cancel();
                installer.abandonSession(id);
            }
        }
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            status(context);
            notificationManager(context).cancel(NOTIFICATION_ID);
            AgentSessionService.resumeAfterUpdate(context);
            UpdateResumeService.start(context);
            return;
        }
        if (!ACTION_RESULT.equals(intent.getAction())) return;
        synchronized (AgentSelfUpdate.class) {
            SharedPreferences prefs = preferences(context);
            int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
            if (id < 0 || id != prefs.getInt("session", -1)) return;
            int result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            long target = prefs.getLong("target", -1);
            if (result == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (!enabled(context) || prefs.getBoolean("cancelApproval", false) || confirmation == null) {
                    cancelPending(context);
                    return;
                }
                pendingApproval = PendingIntent.getActivity(context, id, confirmation,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                record(context, "approval_required", target, id);
                notifyOwner(context, "Tether update ready", "Tap to approve installation in Android.", pendingApproval);
            } else {
                notificationManager(context).cancel(NOTIFICATION_ID);
                pendingApproval = null;
                String state = result == PackageInstaller.STATUS_SUCCESS ? "verifying" : "failed";
                if (result != PackageInstaller.STATUS_SUCCESS) UpdateContinuation.clear(context);
                if (result == PackageInstaller.STATUS_FAILURE_ABORTED && prefs.getBoolean("cancelApproval", false)) {
                    state = "cancelled";
                }
                record(context, state, target, -1);
                status(context);
            }
        }
    }

    private static NotificationManager notificationManager(Context context) {
        return context.getSystemService(NotificationManager.class);
    }

    private static void notifyOwner(Context context, String title, String text, PendingIntent action) {
        NotificationManager manager = notificationManager(context);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Tether updates", NotificationManager.IMPORTANCE_DEFAULT));
        manager.notify(NOTIFICATION_ID, new Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(text).setContentIntent(action).setAutoCancel(true).build());
    }
}
