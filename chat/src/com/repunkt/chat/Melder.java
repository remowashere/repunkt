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
 * Schaut alle 15 Minuten (nur mit Netz) bei der Gateway nach Ungelesenem und meldet es leise mit einer
 * Benachrichtigung. Kein Dauerkontakt: das schont den Akku. Ist die App offen, wartet sie selbst auf Neues.
 */
public final class Melder extends JobService {
    static final int JOB = 71;
    static final String KANAL = "chat";
    static volatile boolean appOffen;

    static void planen(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (Gw.laden(c) == null) { js.cancel(JOB); return; }
        js.schedule(new JobInfo.Builder(JOB, new ComponentName(c, Melder.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(15 * 60 * 1000L)
            .setPersisted(true)
            .build());
    }

    @Override public boolean onStartJob(final JobParameters p) {
        new Thread(() -> { pruefen(this); jobFinished(p, false); }).start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters p) { return true; }

    /** Ungelesenes abholen und (falls neu) melden. Laeuft im Hintergrund-Thread. */
    static void pruefen(Context c) {
        Gw gw = Gw.laden(c);
        if (gw == null || appOffen) return;
        try {
            JSONArray r = gw.raeume().optJSONArray("rooms");
            int summe = 0; String wer = null, was = null; long neuste = 0;
            for (int i = 0; r != null && i < r.length(); i++) {
                JSONObject o = r.getJSONObject(i);
                int n = o.optInt("unread");
                if (n <= 0) continue;
                summe += n;
                if (o.optLong("ts") > neuste) { neuste = o.optLong("ts"); wer = o.optString("name"); was = o.optString("preview"); }
            }
            zaehler(c, summe);
            SharedPreferences p = Gw.prefs(c);
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (summe == 0) { nm.cancel(JOB); p.edit().putLong("gemeldet", 0).apply(); return; }
            if (neuste <= p.getLong("gemeldet", 0)) return; // dazu schon gemeldet
            p.edit().putLong("gemeldet", neuste).apply();
            melden(c, summe, wer, was);
        } catch (Exception ignored) { }
    }

    /** Ungelesene an den Startbildschirm melden (verbreitetes Badge-Signal, z. B. fuer Launcher mit Zaehlern). */
    static void zaehler(Context c, int n) {
        c.sendBroadcast(new Intent("android.intent.action.BADGE_COUNT_UPDATE")
            .putExtra("badge_count", n)
            .putExtra("badge_count_package_name", c.getPackageName())
            .putExtra("badge_count_class_name", MainActivity.class.getName()));
    }

    static void melden(Context c, int summe, String wer, String was) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(KANAL) == null) {
            NotificationChannel k = new NotificationChannel(KANAL, c.getString(R.string.app_name), NotificationManager.IMPORTANCE_DEFAULT);
            k.enableVibration(true);
            nm.createNotificationChannel(k);
        }
        PendingIntent pi = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(c, KANAL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(c.getResources().getQuantityString(R.plurals.new_messages, summe, summe))
            .setContentText(wer + ": " + was)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setNumber(summe) // Zaehler fuer Startbildschirme mit Badges
            .build();
        nm.notify(JOB, n);
    }

    /** Nach dem Einschalten neu planen. */
    public static final class Start extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) { planen(c); }
    }
}
