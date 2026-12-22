package com.repunkt.alarms;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.json.JSONObject;

/** The system alarm went off: work out what is due and start ringing. Not exported. */
public class FireReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        // AlarmManager keeps the CPU awake only until onReceive returns; hold our own lock until the
        // ringing service has taken over.
        RingService.holdBridge(c);
        JSONObject ev = Store.get(c).fire();
        if (ev != null) RingService.ring(c, ev);
        else RingService.dropBridge();
    }
}
