package com.repunkt.alarms;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.AlarmClock;
import android.util.Log;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Calendar;

/**
 * The standard alarm-clock intents, so other apps (and voice) can use this app:
 * SET_ALARM, SHOW_ALARMS, DISMISS_ALARM, SNOOZE_ALARM, SET_TIMER, SHOW_TIMERS.
 * Has no window of its own; it either does the job and says so in a toast (EXTRA_SKIP_UI), or
 * opens the main screen on the result.
 */
public class ApiActivity extends Activity {

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        try { handle(getIntent()); } catch (Exception e) { Log.e(Store.TAG, "intent failed", e); }
        finish();
    }

    void handle(Intent i) {
        String a = i.getAction() == null ? "" : i.getAction();
        boolean skip = i.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false);
        Store s = Store.get(this);
        long now = System.currentTimeMillis();
        Log.i(Store.TAG, "intent " + a + " " + i.getExtras());
        switch (a) {
            case AlarmClock.ACTION_SET_ALARM: {
                if (!i.hasExtra(AlarmClock.EXTRA_HOUR)) { open("new", 0); return; }
                int hour = clamp(i.getIntExtra(AlarmClock.EXTRA_HOUR, 0), 23);
                int minute = clamp(i.getIntExtra(AlarmClock.EXTRA_MINUTES, 0), 59);
                String label = i.getStringExtra(AlarmClock.EXTRA_MESSAGE);
                int days = days(i);
                // the same alarm again: switch the existing one on instead of adding a copy
                Alarm al = null;
                for (Alarm x : s.alarms)
                    if (x.hour == hour && x.minute == minute && x.days == days && (label == null || label.equals(x.label))) al = x;
                if (al == null) {
                    al = s.add(hour, minute);
                    al.days = days;
                    if (label != null) al.label = label;
                    al.vibrate = i.getBooleanExtra(AlarmClock.EXTRA_VIBRATE, true);
                    String tone = i.getStringExtra(AlarmClock.EXTRA_RINGTONE);
                    // "silent" is not honoured: an alarm that makes no sound is not an alarm
                    if (tone != null && !AlarmClock.VALUE_RINGTONE_SILENT.equals(tone)) al.sound = tone;
                }
                al.set(true, now);
                s.schedule();
                toast("Alarm " + al.time() + " · in " + Alarm.until(al.next(now), now));
                if (!skip) open("select", al.id);
                return;
            }
            case AlarmClock.ACTION_SET_TIMER: {
                int secs = i.getIntExtra(AlarmClock.EXTRA_LENGTH, 0);
                if (secs <= 0) { open("timer", 0); return; }
                String label = i.getStringExtra(AlarmClock.EXTRA_MESSAGE);
                startTimer(this, secs, label);
                if (!skip) open(null, 0);
                return;
            }
            case AlarmClock.ACTION_DISMISS_ALARM: {
                if (RingService.ringing()) { RingService.I.dismiss(); return; }
                // not ringing: switch off the alarm that was named, if any
                if (i.hasExtra(AlarmClock.EXTRA_HOUR)) {
                    int hour = i.getIntExtra(AlarmClock.EXTRA_HOUR, -1), minute = i.getIntExtra(AlarmClock.EXTRA_MINUTES, 0);
                    for (Alarm x : s.alarms) if (x.hour == hour && x.minute == minute && x.on) {
                        x.set(false, now);
                        toast("Alarm " + x.time() + " off");
                    }
                    s.schedule();
                    return;
                }
                open(null, 0);
                return;
            }
            case AlarmClock.ACTION_SNOOZE_ALARM:
                if (RingService.ringing())
                    RingService.I.snooze(i.getIntExtra(AlarmClock.EXTRA_ALARM_SNOOZE_DURATION, 0), false);
                return;
            default: // SHOW_ALARMS, SHOW_TIMERS
                open(null, 0);
        }
    }

    /** Start a countdown that rings like an alarm (snooze = 1 more minute). */
    static void startTimer(android.content.Context c, int secs, String label) {
        Store s = Store.get(c);
        long at = System.currentTimeMillis() + secs * 1000L;
        s.addPending(at, "timer", label == null ? "" : label, "", true, 1, -1, 0);
        s.schedule();
        Toast.makeText(c, "Timer · rings at " + RingService.clock(at), Toast.LENGTH_SHORT).show();
    }

    static int clamp(int v, int max) { return Math.max(0, Math.min(max, v)); }

    /** EXTRA_DAYS holds java.util.Calendar days (SUNDAY = 1 … SATURDAY = 7). */
    static int days(Intent i) {
        int d = 0;
        ArrayList<Integer> list = null;
        try { list = i.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS); } catch (Exception ignored) { }
        if (list != null) for (Integer x : list) if (x != null && x >= Calendar.SUNDAY && x <= Calendar.SATURDAY) d |= Alarm.bit(x);
        int[] arr = null;
        try { arr = i.getIntArrayExtra(AlarmClock.EXTRA_DAYS); } catch (Exception ignored) { }
        if (arr != null) for (int x : arr) if (x >= Calendar.SUNDAY && x <= Calendar.SATURDAY) d |= Alarm.bit(x);
        return d;
    }

    void toast(String t) { Toast.makeText(this, t, Toast.LENGTH_SHORT).show(); }

    void open(String what, int id) {
        Intent m = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if ("new".equals(what)) m.putExtra("new", true);
        if ("timer".equals(what)) m.putExtra("timer", true);
        if ("select".equals(what)) m.putExtra("select", id);
        startActivity(m);
    }
}
