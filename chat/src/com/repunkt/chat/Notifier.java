package com.repunkt.chat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Checks the gateway for unread messages every 15 minutes (only with a network) and reports them
 * quietly with a notification. No constant connection: that saves the battery. If the app is open,
 * it waits for updates itself.
 */
public final class Notifier extends JobService {
    static final int JOB = 71;
    static final String CHANNEL = "chat";
    static volatile boolean appOpen;

    static void schedule(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (Gateway.load(c) == null) { js.cancel(JOB); return; }
        js.schedule(new JobInfo.Builder(JOB, new ComponentName(c, Notifier.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(15 * 60 * 1000L)
            .setPersisted(true)
            .build());
    }

    @Override public boolean onStartJob(final JobParameters p) {
        new Thread(() -> { check(this); jobFinished(p, false); }).start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters p) { return true; }

    /** Fetch unread messages and (if new) report them. Runs on a background thread. */
    static void check(Context c) {
        Gateway gw = Gateway.load(c);
        if (gw == null || appOpen) return;
        try {
            JSONArray r = gw.rooms().optJSONArray("rooms");
            int total = 0; String who = null, what = null; long newest = 0;
            for (int i = 0; r != null && i < r.length(); i++) {
                JSONObject o = r.getJSONObject(i);
                int n = o.optInt("unread");
                if (n <= 0) continue;
                total += n;
                if (o.optLong("ts") > newest) { newest = o.optLong("ts"); who = o.optString("name"); what = o.optString("preview"); }
            }
            badge(c, total);
            SharedPreferences p = Gateway.prefs(c);
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (total == 0) { nm.cancel(JOB); p.edit().putLong("gemeldet", 0).apply(); return; }
            if (newest <= p.getLong("gemeldet", 0)) return; // already reported this
            p.edit().putLong("gemeldet", newest).apply();
            notify(c, total, who, what);
        } catch (Exception ignored) { }
    }

    /** Report the unread count to the home screen (common badge signal, e.g. for launchers with counters). */
    static void badge(Context c, int n) {
        c.sendBroadcast(new Intent("android.intent.action.BADGE_COUNT_UPDATE")
            .putExtra("badge_count", n)
            .putExtra("badge_count_package_name", c.getPackageName())
            .putExtra("badge_count_class_name", MainActivity.class.getName()));
    }

    static void notify(Context c, int total, String who, String what) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, c.getString(R.string.app_name), NotificationManager.IMPORTANCE_DEFAULT);
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
        }
        PendingIntent pi = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(c.getResources().getQuantityString(R.plurals.new_messages, total, total))
            .setContentText(who + ": " + what)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setNumber(total) // counter for home screens with badges
            .build();
        nm.notify(JOB, n);
    }

    /** Reschedule after boot. */
    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) { schedule(c); }
    }
}
