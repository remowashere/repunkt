package com.repunkt.weather;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Background refresh, about once an hour while there is a network. The job is persisted, so the
 * system keeps it across reboots; Boot schedules it again anyway in case it was dropped.
 *
 * Each run: if "my location" is used and the stored fix is stale, ask for one fresh fix (up to
 * 30 s), then fetch and write MP02/weather.txt.
 */
public class RefreshJob extends JobService {

    static final int ID = 1;
    static final long PERIOD_MS = 60 * 60 * 1000L, FLEX_MS = 15 * 60 * 1000L, FIX_TIMEOUT_MS = 30000;

    /** Schedule the hourly job unless it is already there. */
    static void schedule(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null || js.getPendingJob(ID) != null) return;
        js.schedule(new JobInfo.Builder(ID, new ComponentName(c, RefreshJob.class))
            .setPeriodic(PERIOD_MS, FLEX_MS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build());
    }

    @Override public boolean onStartJob(final JobParameters params) {
        Runnable fetch = () -> new Thread(() -> {
            boolean ok;
            try { Forecast.update(this); ok = true; } catch (Exception e) { ok = false; }
            jobFinished(params, !ok); // failed: retry with back-off
        }).start();
        if (Where.stale(this)) Where.locate(this, FIX_TIMEOUT_MS, got -> fetch.run());
        else fetch.run();
        return true; // still working
    }

    @Override public boolean onStopJob(JobParameters params) { return true; }
}
