package com.repunkt.messages;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * MMS notification (WAP push). Required for a default SMS app; MMS itself is not supported here, so
 * we only tell the user one arrived. The message is not downloaded.
 */
public class MmsReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { Notifier.mms(c); }
}
