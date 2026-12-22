package com.repunkt.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.provider.CallLog;
import android.telecom.TelecomManager;

/**
 * Missed-call notification. As default dialer Telecom does not post its own one but sends us
 * ACTION_SHOW_MISSED_CALLS_NOTIFICATION with the count (and the number when there is just one);
 * a count of 0 means "clear it". Also sent again after a reboot for calls still marked new.
 */
public class MissedCalls extends BroadcastReceiver {
    static final int ID = 1;
    static final String CHANNEL = "missed";

    @Override public void onReceive(Context c, Intent i) {
        if (!TelecomManager.ACTION_SHOW_MISSED_CALLS_NOTIFICATION.equals(i.getAction())) return;
        int n = i.getIntExtra(TelecomManager.EXTRA_NOTIFICATION_COUNT, 0);
        String number = i.getStringExtra(TelecomManager.EXTRA_NOTIFICATION_PHONE_NUMBER);
        show(c, n, number);
    }

    static void show(Context c, int n, String number) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (n <= 0) { nm.cancel(ID); return; }
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, c.getString(R.string.missed_calls_channel), NotificationManager.IMPORTANCE_DEFAULT);
            ch.setSound(null, null); // the call itself already rang
            nm.createNotificationChannel(ch);
        }
        String who = null;
        if (number != null && !number.isEmpty()) {
            who = Contacts.lookup(c, number);
            if (who == null) who = Dial.pretty(c, number);
        }
        PendingIntent open = PendingIntent.getActivity(c, 0,
            new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_missed_call)
            .setContentTitle(n == 1 ? c.getString(R.string.missed_call) : c.getString(R.string.n_missed_calls, n))
            .setNumber(n)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(open)
            .setAutoCancel(true);
        if (who != null) b.setContentText(who);
        nm.notify(ID, b.build());
    }

    /**
     * The user has seen the call list: drop the notification and mark missed calls as read, so neither
     * Telecom (after a reboot) nor the launcher's counter brings them back.
     */
    static void clear(Context c) {
        ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE)).cancel(ID);
        try { ((TelecomManager) c.getSystemService(Context.TELECOM_SERVICE)).cancelMissedCallsNotification(); }
        catch (Exception ignored) { } // only allowed for the default dialer
        new Thread(() -> {
            try {
                ContentValues v = new ContentValues();
                v.put(CallLog.Calls.NEW, 0);
                v.put(CallLog.Calls.IS_READ, 1);
                c.getContentResolver().update(CallLog.Calls.CONTENT_URI, v,
                    CallLog.Calls.TYPE + "=" + CallLog.Calls.MISSED_TYPE + " AND (" + CallLog.Calls.NEW + "=1 OR "
                        + CallLog.Calls.IS_READ + "=0)", null);
            } catch (Exception ignored) { } // no WRITE_CALL_LOG
        }).start();
    }
}
