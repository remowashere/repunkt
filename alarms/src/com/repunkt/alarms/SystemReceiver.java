package com.repunkt.alarms;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Re-arms the next alarm whenever the system forgets it or its moment moves: after a (locked) boot,
 * a clock or time-zone change, and after this app was updated. A ring missed by at most 30 minutes
 * (phone was off) is set in the past, so AlarmManager fires it at once.
 */
public class SystemReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Log.i(Store.TAG, "re-arm after " + i.getAction());
        Store.get(c).schedule();
    }
}
