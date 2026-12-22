package com.repunkt.alarms;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * All alarms, the pending one-off rings (snoozes, timers, test rings) and the scheduling.
 *
 * Everything lives in one JSON string in device-protected storage, so it can be read before the
 * PIN is entered after a reboot (direct boot). One instance per process ({@link #get}); every
 * component works on it from the main thread, so there is a single, current copy.
 *
 * Only the single earliest ring is handed to AlarmManager, with setAlarmClock(): exact, fires in
 * doze, and shows up as the system's "next alarm". What it is for is remembered in {@link #next}
 * ({at, ids}); when it fires, {@link #fire} looks it up there.
 *
 * Missed rings: if the phone was off (or the clock jumped) and a ring is at most {@link #GRACE} late,
 * it still rings, straight away. Anything older is dropped (one-off alarms switch off).
 */
final class Store {
    static final String TAG = "repunkt.alarms";
    static final long GRACE = 30 * 60_000L;
    static final String FIRE = "com.repunkt.alarms.FIRE";

    private static Store one;

    private final Context c;            // device-protected context
    private final SharedPreferences sp;
    final List<Alarm> alarms = new ArrayList<>();
    final List<JSONObject> pending = new ArrayList<>(); // {id, at, kind, label, sound, vibrate, snooze, alarm, auto}
    JSONObject next;                    // what the system alarm is set for: {at, ids:["a3","p7"]}
    int seq;
    long notBefore;                     // just rang at this moment: never schedule that same ring again

    static synchronized Store get(Context any) {
        if (one == null) one = new Store(any.getApplicationContext() != null ? any.getApplicationContext() : any);
        return one;
    }

    private Store(Context app) {
        c = app.createDeviceProtectedStorageContext();
        sp = c.getSharedPreferences("alarms", Context.MODE_PRIVATE);
        try {
            JSONObject o = new JSONObject(sp.getString("store", "{}"));
            seq = o.optInt("seq", 0);
            JSONArray a = o.optJSONArray("alarms");
            if (a != null) for (int i = 0; i < a.length(); i++) alarms.add(Alarm.from(a.getJSONObject(i)));
            JSONArray p = o.optJSONArray("pending");
            if (p != null) for (int i = 0; i < p.length(); i++) pending.add(p.getJSONObject(i));
            next = o.optJSONObject("next");
        } catch (Exception e) { Log.e(TAG, "store unreadable, starting empty", e); }
        sort();
    }

    /** Write synchronously: a receiver may be killed right after it returns. */
    void save() {
        try {
            JSONObject o = new JSONObject();
            JSONArray a = new JSONArray();
            for (Alarm x : alarms) a.put(x.json());
            JSONArray p = new JSONArray();
            for (JSONObject x : pending) p.put(x);
            o.put("seq", seq).put("alarms", a).put("pending", p);
            if (next != null) o.put("next", next);
            sp.edit().putString("store", o.toString()).commit();
        } catch (Exception e) { Log.e(TAG, "save failed", e); }
    }

    void sort() {
        Collections.sort(alarms, (x, y) -> x.hour != y.hour ? x.hour - y.hour : x.minute != y.minute ? x.minute - y.minute : x.id - y.id);
        Collections.sort(pending, (x, y) -> Long.compare(x.optLong("at"), y.optLong("at")));
    }

    Alarm find(int id) {
        for (Alarm a : alarms) if (a.id == id) return a;
        return null;
    }

    JSONObject findPending(int id) {
        for (JSONObject p : pending) if (p.optInt("id") == id) return p;
        return null;
    }

    Alarm add(int hour, int minute) {
        Alarm a = new Alarm();
        a.id = ++seq;
        a.hour = hour;
        a.minute = minute;
        a.set(true, System.currentTimeMillis());
        alarms.add(a);
        sort();
        return a;
    }

    void delete(Alarm a) { alarms.remove(a); }

    /** A one-off ring at `at`: a snooze, a timer or a test. */
    JSONObject addPending(long at, String kind, String label, String sound, boolean vibrate, int snooze, int alarm, int auto) {
        JSONObject p = new JSONObject();
        try {
            p.put("id", ++seq).put("at", at).put("kind", kind).put("label", label == null ? "" : label)
             .put("sound", sound == null ? "" : sound).put("vibrate", vibrate).put("snooze", snooze)
             .put("alarm", alarm).put("auto", auto);
        } catch (Exception ignored) { }
        pending.add(p);
        sort();
        return p;
    }

    // ---------- scheduling ----------

    /** Save, then hand the earliest ring to AlarmManager (or cancel if there is none). Safe to call any time. */
    void schedule() {
        long now = System.currentTimeMillis();
        // drop what is too old to still ring
        for (Alarm a : alarms) if (a.on && a.once() && (a.at == 0 || a.at < now - GRACE)) {
            if (a.at == 0) a.at = a.nextAfter(now); else a.on = false;
        }
        for (int i = pending.size() - 1; i >= 0; i--) if (pending.get(i).optLong("at") < now - GRACE) pending.remove(i);

        long best = Long.MAX_VALUE;
        List<String> ids = new ArrayList<>();
        // a repeating alarm that should have rung but did not (phone off, clock moved): still due
        if (next != null) {
            long was = next.optLong("at");
            JSONArray w = next.optJSONArray("ids");
            if (was <= now && was >= now - GRACE && w != null)
                for (int i = 0; i < w.length(); i++) {
                    String id = w.optString(i);
                    if (!id.startsWith("a")) continue;
                    Alarm a = find(parse(id));
                    if (a != null && a.on && !a.once()) { best = Math.min(best, was); }
                }
            if (best != Long.MAX_VALUE)
                for (int i = 0; i < w.length(); i++) {
                    Alarm a = w.optString(i).startsWith("a") ? find(parse(w.optString(i))) : null;
                    if (a != null && a.on && !a.once()) ids.add("a" + a.id);
                }
        }
        long from = Math.max(now, notBefore);
        for (Alarm a : alarms) {
            long t = a.next(from);
            if (t == Long.MAX_VALUE) continue;
            if (t < best - 999) { best = t; ids.clear(); }
            if (Math.abs(t - best) < 1000 && !ids.contains("a" + a.id)) ids.add("a" + a.id);
        }
        for (JSONObject p : pending) {
            long t = p.optLong("at");
            if (t < best - 999) { best = t; ids.clear(); }
            if (Math.abs(t - best) < 1000) ids.add("p" + p.optInt("id"));
        }

        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        PendingIntent fire = PendingIntent.getBroadcast(c, 0,
            new Intent(FIRE).setClass(c, FireReceiver.class), PendingIntent.FLAG_UPDATE_CURRENT);
        if (best == Long.MAX_VALUE) {
            next = null;
            am.cancel(fire);
            Log.i(TAG, "nothing scheduled");
        } else {
            try {
                next = new JSONObject().put("at", best).put("ids", new JSONArray(ids));
            } catch (Exception ignored) { }
            PendingIntent show = PendingIntent.getActivity(c, 1,
                new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT);
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(best, show), fire);
            Log.i(TAG, "scheduled " + new java.util.Date(best) + " for " + ids);
        }
        save();
    }

    static int parse(String id) {
        try { return Integer.parseInt(id.substring(1)); } catch (Exception e) { return -1; }
    }

    /**
     * The system alarm went off. Returns what should ring now (merged into one event), or null if it
     * was early or stale. One-off alarms switch off, pending rings are used up; then the next is set.
     */
    JSONObject fire() {
        long now = System.currentTimeMillis();
        JSONObject ev = null;
        if (next != null && next.optLong("at") <= now + 5000) {
            JSONArray w = next.optJSONArray("ids");
            List<String> labels = new ArrayList<>();
            for (int i = 0; w != null && i < w.length(); i++) {
                String id = w.optString(i);
                JSONObject e = null;
                if (id.startsWith("a")) {
                    Alarm a = find(parse(id));
                    if (a == null || !a.on) continue;
                    e = event(a);
                    if (a.once()) { a.on = false; a.at = 0; }
                } else {
                    JSONObject p = findPending(parse(id));
                    if (p == null) continue;
                    pending.remove(p);
                    e = p;
                }
                try { e.put("at", next.optLong("at")); } catch (Exception ignored) { }
                if (ev == null) ev = e;
                String l = e.optString("label");
                if (!l.isEmpty() && !labels.contains(l)) labels.add(l);
            }
            if (ev != null) try { ev.put("label", android.text.TextUtils.join(" · ", labels)); } catch (Exception ignored) { }
            notBefore = next.optLong("at");
            next = null;
        }
        schedule();
        return ev;
    }

    static JSONObject event(Alarm a) {
        JSONObject e = new JSONObject();
        try {
            e.put("kind", "alarm").put("alarm", a.id).put("label", a.label).put("sound", a.sound)
             .put("vibrate", a.vibrate).put("snooze", a.snooze).put("auto", 0);
        } catch (Exception ignored) { }
        return e;
    }
}
