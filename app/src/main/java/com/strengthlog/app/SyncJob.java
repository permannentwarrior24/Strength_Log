package com.strengthlog.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.IOException;

public final class SyncJob extends JobService {
    private static final int JOB_ID = 101;
    private Thread worker;
    private JobParameters current;

    static void schedule(Context context) {
        SharedPreferences prefs = AppState.preferences(context);
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (!prefs.getBoolean("github_auto", false) || !prefs.contains("github_encrypted_token")
            || prefs.getString("directory", "").isEmpty()) {
            scheduler.cancel(JOB_ID);
            return;
        }
        scheduler.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(context, SyncJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .setMinimumLatency(1000)
            .build());
    }

    @Override public boolean onStartJob(JobParameters params) {
        current = params;
        worker = new Thread(() -> {
            boolean retry = false;
            String message;
            try {
                message = GitHubSync.run(this);
            } catch (GitHubSync.SyncException ex) {
                message = ex.getMessage();
                retry = ex.status == 429 || ex.status >= 500;
            } catch (Exception ex) {
                message = MainActivity.errorMessage(ex);
                retry = ex instanceof IOException;
            }
            String result = message;
            boolean again = retry;
            getMainExecutorCompat(() -> {
                if (current != params) return;
                AppState.preferences(this).edit().putString("github_status", result).apply();
                current = null;
                worker = null;
                jobFinished(params, again);
            });
        }, "strengthlog-sync");
        worker.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (current != null && current.getJobId() == params.getJobId()) {
            current = null;
            if (worker != null) worker.interrupt();
            worker = null;
        }
        return true;
    }

    private void getMainExecutorCompat(Runnable action) {
        new android.os.Handler(getMainLooper()).post(action);
    }
}
