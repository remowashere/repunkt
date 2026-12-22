package com.repunkt.messages;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Notifications (one per conversation) and the unread badge for the launcher.
 * The badge uses the same BADGE_COUNT_UPDATE broadcast as repunkt's Chat, which Bold counts.
 */
final class Notifier {
    private Notifier() { }

    static final String CHANNEL = "sms";
    static final String TAG = "thread";
    static final int FAILED = 1, MMS = 2; // ids in their own tags

    private static NotificationManager nm(Context c) {
        NotificationManager m = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (m.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, c.getString(R.string.channel), NotificationManager.IMPORTANCE_HIGH);
            ch.enableVibration(true);
            m.createNotificationChannel(ch);
        }
        return m;
    }

    private static PendingIntent open(Context c, long thread, String address) {
        Intent i = new Intent(c, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("thread", thread).putExtra("address", address);
        return PendingIntent.getActivity(c, (int) thread, i, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** A new SMS arrived. If that conversation is on screen, just buzz; the view refreshes itself. */
    static void incoming(Context c, long thread, String from, String text) {
        if (thread >= 0 && MainActivity.onScreen == thread) {
            try { ((Vibrator) c.getSystemService(Context.VIBRATOR_SERVICE)).vibrate(VibrationEffect.createOneShot(120, 128)); }
            catch (Exception ignored) { }
        } else {
            Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(Store.name(c, from))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setContentIntent(open(c, thread, from))
                .setAutoCancel(true)
                .build();
            nm(c).notify(TAG, (int) thread, n);
        }
        badge(c);
    }

    static void failed(Context c, long thread, String to) {
        Notification n = new Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(c.getString(R.string.failed_title))
            .setContentText(c.getString(R.string.failed_text, Store.name(c, to)))
            .setContentIntent(open(c, thread, to))
            .setAutoCancel(true)
            .build();
        nm(c).notify("failed", FAILED, n);
    }

    static void mms(Context c) {
        Notification n = new Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(c.getString(R.string.mms_title))
            .setContentText(c.getString(R.string.mms_text))
            .setAutoCancel(true)
            .build();
        nm(c).notify("mms", MMS, n);
    }

    static void cancel(Context c, long thread) {
        NotificationManager m = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        m.cancel(TAG, (int) thread);
        m.cancel("failed", FAILED);
    }

    /** Tell the launcher how many messages are unread. Reads the store: call off the UI thread. */
    static void badge(Context c) {
        c.sendBroadcast(new Intent("android.intent.action.BADGE_COUNT_UPDATE")
            .putExtra("badge_count", Store.unread(c))
            .putExtra("badge_count_package_name", c.getPackageName())
            .putExtra("badge_count_class_name", MainActivity.class.getName()));
    }
}
