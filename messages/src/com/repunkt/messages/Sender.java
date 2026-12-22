package com.repunkt.messages;

import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Telephony;
import android.telephony.SmsManager;
import java.util.ArrayList;

/**
 * Sends an SMS. As the default SMS app we must store it ourselves: it goes into the outbox first and
 * StatusReceiver moves it to "sent" or "failed" (and marks it delivered) as the network reports back.
 * When we are not the default app Android stores it for us, so we only send.
 */
final class Sender {
    private Sender() { }

    static final String SENT = "com.repunkt.messages.SENT", DELIVERED = "com.repunkt.messages.DELIVERED";

    static boolean isDefault(Context c) {
        return c.getPackageName().equals(Telephony.Sms.getDefaultSmsPackage(c));
    }

    /** Send text to address. Returns true if it was handed to the radio; throws nothing. Run off the UI thread. */
    static boolean send(Context c, String address, String text) {
        SmsManager sm = SmsManager.getDefault();
        ArrayList<String> parts = sm.divideMessage(text);
        Uri row = null;
        if (isDefault(c)) {
            ContentValues v = new ContentValues();
            v.put(Telephony.Sms.ADDRESS, address);
            v.put(Telephony.Sms.BODY, text);
            v.put(Telephony.Sms.DATE, System.currentTimeMillis());
            v.put(Telephony.Sms.READ, 1);
            v.put(Telephony.Sms.SEEN, 1);
            v.put(Telephony.Sms.STATUS, Telephony.Sms.STATUS_NONE);
            long t = Store.thread(c, address);
            if (t >= 0) v.put(Telephony.Sms.THREAD_ID, t);
            try { row = c.getContentResolver().insert(Telephony.Sms.Outbox.CONTENT_URI, v); } catch (Exception ignored) { }
        }
        ArrayList<PendingIntent> sent = null, delivered = null;
        if (row != null) {
            sent = new ArrayList<>();
            delivered = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                boolean last = i == parts.size() - 1;
                // Same row for every part, so the request code (part index) keeps the PendingIntents apart.
                sent.add(PendingIntent.getBroadcast(c, i, new Intent(SENT, row, c, StatusReceiver.class)
                    .putExtra("last", last), PendingIntent.FLAG_UPDATE_CURRENT));
                delivered.add(last ? PendingIntent.getBroadcast(c, 0, new Intent(DELIVERED, row, c, StatusReceiver.class),
                    PendingIntent.FLAG_UPDATE_CURRENT) : null);
            }
        }
        try {
            sm.sendMultipartTextMessage(address, null, parts, sent, delivered);
            return true;
        } catch (Exception e) {
            if (row != null) StatusReceiver.setType(c, row, Telephony.Sms.MESSAGE_TYPE_FAILED, null);
            return false;
        }
    }
}
