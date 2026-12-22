package com.repunkt.weather;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** After boot or an app update: make sure the hourly refresh job is scheduled. */
public class Boot extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { RefreshJob.schedule(c); }
}
