package com.repunkt.messages;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Telephony;
import android.telephony.SmsMessage;

/**
 * Incoming SMS. Android sends SMS_DELIVER only to the default SMS app, which must store the message
 * itself (nobody else will). Long messages arrive as several parts in one broadcast; we join them.
 */
public class SmsReceiver extends BroadcastReceiver {

    @Override public void onReceive(Context c, Intent i) {
        if (!Telephony.Sms.Intents.SMS_DELIVER_ACTION.equals(i.getAction())) return;
        SmsMessage[] parts = Telephony.Sms.Intents.getMessagesFromIntent(i);
        if (parts == null || parts.length == 0 || parts[0] == null) return;
        StringBuilder body = new StringBuilder();
        for (SmsMessage m : parts) if (m != null && m.getDisplayMessageBody() != null) body.append(m.getDisplayMessageBody());
        String from = parts[0].getDisplayOriginatingAddress();
        int sub = i.getIntExtra("subscription", -1); // PhoneConstants.SUBSCRIPTION_KEY
        final String text = body.toString();
        final long sentAt = parts[0].getTimestampMillis();
        final Context app = c.getApplicationContext();
        final PendingResult done = goAsync(); // store + notify off the main thread
        new Thread(() -> {
            try {
                Uri row = Store.storeIncoming(app, from, text, sentAt, sub);
                Notifier.incoming(app, Store.threadOf(app, row), from, text);
            } finally { done.finish(); }
        }).start();
    }
}
