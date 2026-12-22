package com.repunkt.messages;

import android.app.Service;
import android.content.Intent;
import android.net.Uri;
import android.os.IBinder;

/**
 * "Respond via message": the call screen asks us to send a short text to a caller, without UI.
 * Data is sms:/smsto:<number>, the text is in EXTRA_TEXT.
 */
public class RespondService extends Service {

    @Override public int onStartCommand(Intent i, int flags, int id) {
        final String to = i == null ? null : MainActivity.recipient(i.getData());
        final String text = i == null ? null : i.getStringExtra(Intent.EXTRA_TEXT);
        if (to == null || to.isEmpty() || text == null || text.trim().isEmpty()) { stopSelf(id); return START_NOT_STICKY; }
        new Thread(() -> { Sender.send(this, to, text.trim()); stopSelf(id); }).start();
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
