package chat.dclaze.tether.browser;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;

/** Retry an owner-revoked credential independently of live agent transport and Activity. */
public final class AgentRevocationJobService extends JobService {
    private static final int JOB_ID = 9431;
    private JobParameters running;

    static void schedule(Context context) {
        if (!new AgentPairingStore(context).hasPendingRevocation()) return;
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(JOB_ID) != null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, AgentRevocationJobService.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build();
        // Keep the tombstone even if Android temporarily refuses to schedule.
        // A later foreground or sticky-service entry will retry scheduling.
        try { scheduler.schedule(job); } catch (RuntimeException unavailable) { }
    }

    @Override public boolean onStartJob(JobParameters params) {
        AgentPairingStore store = new AgentPairingStore(this);
        JSONObject record = store.readPendingRevocation();
        if (record == null) {
            if (!store.hasPendingRevocation()) return false;
            // The credential may be temporarily unavailable from Android Keystore.
            // Keep the persisted retry until confirmation is possible.
            running = params;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (running == params) { running = null; jobFinished(params, true); }
            });
            return true;
        }
        running = params;
        new Thread(() -> {
            boolean confirmed = AgentRendezvous.revokePairRequest(record);
            new Handler(Looper.getMainLooper()).post(() -> {
                JSONObject pending = store.readPendingRevocation();
                if (confirmed && pending != null && record.optString("pairId").equals(pending.optString("pairId"))) {
                    store.clear();
                    AgentRendezvous.revocationConfirmed();
                }
                if (running == params) {
                    running = null;
                    jobFinished(params, !confirmed);
                }
            });
        }, "tether-pair-revoke").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (running == params) running = null;
        return true;
    }
}
