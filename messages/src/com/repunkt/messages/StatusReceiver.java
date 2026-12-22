package com.repunkt.messages;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Telephony;
import android.telephony.SmsMessage;

/** Network results for our own messages: sent / failed per part, and the delivery report. */
public class StatusReceiver extends BroadcastReceiver {

    @Override public void onReceive(Context c, Intent i) {
        Uri row = i.getData();
        if (row == null) return;
        if (Sender.SENT.equals(i.getAction())) {
            if (getResultCode() != Activity.RESULT_OK) {
                setType(c, row, Telephony.Sms.MESSAGE_TYPE_FAILED, null);
                long t = Store.threadOf(c, row);
                Notifier.failed(c, t, address(c, row));
            } else if (i.getBooleanExtra("last", true)) {
                // Only an outbox row becomes "sent": an earlier part may already have failed it.
                setType(c, row, Telephony.Sms.MESSAGE_TYPE_SENT, Telephony.Sms.TYPE + "=" + Telephony.Sms.MESSAGE_TYPE_OUTBOX);
            }
        } else if (Sender.DELIVERED.equals(i.getAction())) {
            int status = Telephony.Sms.STATUS_PENDING;
            try {
                SmsMessage m = SmsMessage.createFromPdu(i.getByteArrayExtra("pdu"), i.getStringExtra("format"));
                int s = m.getStatus(); // TP-Status: 0-31 done, 32-63 still trying, 64+ failed
                status = s < 32 ? Telephony.Sms.STATUS_COMPLETE : s < 64 ? Telephony.Sms.STATUS_PENDING : Telephony.Sms.STATUS_FAILED;
            } catch (Exception ignored) { }
            ContentValues v = new ContentValues();
            v.put(Telephony.Sms.STATUS, status);
            try { c.getContentResolver().update(row, v, null, null); } catch (Exception ignored) { }
        }
    }

    static void setType(Context c, Uri row, int type, String where) {
        ContentValues v = new ContentValues();
        v.put(Telephony.Sms.TYPE, type);
        try { c.getContentResolver().update(row, v, where, null); } catch (Exception ignored) { }
    }

    static String address(Context c, Uri row) {
        try (android.database.Cursor k = c.getContentResolver().query(row, new String[]{Telephony.Sms.ADDRESS}, null, null, null)) {
            return k != null && k.moveToFirst() ? k.getString(0) : null;
        } catch (Exception e) { return null; }
    }
}
