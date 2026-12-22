package com.repunkt.bold;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Canvas;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.CalendarContract;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.text.format.DateFormat;
import android.view.View;
import com.repunkt.ui.Ui;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * Bold: launcher for the MP02 (built on our own Launcher.java) with an app grid as the
 * only app view and selectable idle screens (phonefaces).
 * Everything telephony stays as in Launcher (dial digits, speed dial, Accept = call log, ▲ status, ▼ notifications).
 * Data only from what is already there: battery/network/calls/SMS from Launcher, chat counter (badge), next event
 * from the Android calendar, weather from /sdcard/MP02/weather.txt (written by repunkt's Weather app).
 * No network, no persistent service: read in scan() (return, screen on, changes) and at most
 * every 10 minutes on the minute; drawn only on the minute and on changes.
 * Demo data (only for screenshots, shown as DEMO): adb shell am start -n com.repunkt.bold/.Bold --ez demo true [--ei face 0-5]
 */
public class Bold extends Launcher {
    static final String CHAT = "com.repunkt.chat";

    final Faces.Status status = new Faces.Status();
    Faces faces;
    SharedPreferences home;
    boolean demo;
    long lastRead;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        home = getSharedPreferences("heim", MODE_PRIVATE);
        faces = new Faces(this);
        showDemo(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); showDemo(i); }

    void showDemo(Intent i) {
        if (i == null) return;
        demo = i.getBooleanExtra("demo", false); // only while started that way: every Home ends the demo
        if (i.hasExtra("face")) home.edit().putInt("face", Math.max(0, Math.min(Faces.COUNT - 1, i.getIntExtra("face", 0)))).commit();
        if (clock != null) clock.invalidate();
    }

    @Override boolean gridAlways() { return true; }

    int face() {
        if (!home.contains("face") && home.contains("gesicht")) {
            // settings of older builds: the face under its old key, and before that six faces (Modular removed)
            int old = home.getInt("gesicht", 4);
            if (!home.contains("gesichter5")) old = old == 4 ? Faces.SIGNATURE : old == 5 ? Faces.ADAPTIVE : old == 3 ? Faces.SIGNATURE : old;
            home.edit().putInt("face", old).remove("gesicht").remove("gesichter5").commit();
        }
        return Math.max(0, Math.min(Faces.COUNT - 1, home.getInt("face", Faces.SIGNATURE)));
    }

    @Override boolean drawIdle(Canvas c, View v) {
        Faces.Status s = demo ? Faces.Status.demoValues(this) : capture();
        faces.draw(c, v.getWidth(), v.getHeight(), face(), s, demo);
        if (!demo && System.currentTimeMillis() - lastRead > 10 * 60000L) scan(); // keep the event countdown fresh
        return true;
    }

    /** Current status from Launcher and the data read alongside. */
    Faces.Status capture() {
        Faces.Status s = status;
        s.now = System.currentTimeMillis();
        s.h24 = DateFormat.is24HourFormat(this);
        s.battery = battery >= 0 ? battery : ((android.os.BatteryManager) getSystemService(BATTERY_SERVICE)).getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        s.charging = charging;
        s.bars = airplaneMode() ? 0 : Math.max(0, signal);
        s.airplane = airplaneMode();
        s.net = netName();
        s.netIssue = netNotice();
        s.calls = missedCalls;
        s.sms = unreadSms;
        s.chat = Counter.count(this, CHAT);
        s.chatPresent = start(CHAT) != null;
        s.silent = ((android.media.AudioManager) getSystemService(AUDIO_SERVICE)).getRingerMode() != android.media.AudioManager.RINGER_MODE_NORMAL;
        return s;
    }

    String netName() {
        if (airplaneMode()) return "";
        try {
            NetworkInfo w = ((ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).getActiveNetworkInfo();
            if (w != null && w.isConnected() && w.getType() == ConnectivityManager.TYPE_WIFI) return "WI-FI";
        } catch (Exception ignored) { }
        try {
            switch (tm.getNetworkType()) {
                case TelephonyManager.NETWORK_TYPE_LTE: return "4G";
                case TelephonyManager.NETWORK_TYPE_HSPAP: case TelephonyManager.NETWORK_TYPE_HSPA: case TelephonyManager.NETWORK_TYPE_HSDPA:
                case TelephonyManager.NETWORK_TYPE_HSUPA: case TelephonyManager.NETWORK_TYPE_UMTS: return "3G";
                case TelephonyManager.NETWORK_TYPE_EDGE: case TelephonyManager.NETWORK_TYPE_GPRS: case TelephonyManager.NETWORK_TYPE_GSM: return "2G";
            }
        } catch (Exception ignored) { }
        return "";
    }

    /** In the background (from scan()): event, weather, next alarm. */
    @Override void scanExtra(Context c) {
        lastRead = System.currentTimeMillis();
        event(c);
        weather();
        try {
            android.app.AlarmManager.AlarmClockInfo a = ((android.app.AlarmManager) c.getSystemService(ALARM_SERVICE)).getNextAlarmClock();
            status.alarm = a == null ? 0 : a.getTriggerTime();
        } catch (Exception e) { status.alarm = 0; }
    }

    /** Next event of the visible calendars within the next 36 hours (running ones count too). */
    void event(Context c) {
        status.eventTitle = null;
        if (c.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) { status.calendarAllowed = false; return; }
        status.calendarAllowed = true;
        long now = System.currentTimeMillis();
        Uri.Builder u = CalendarContract.Instances.CONTENT_URI.buildUpon();
        android.content.ContentUris.appendId(u, now - 12 * 3600000L);
        android.content.ContentUris.appendId(u, now + 36 * 3600000L);
        String[] sp = {CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY};
        String where = CalendarContract.Instances.VISIBLE + "=1 AND " + CalendarContract.Instances.END + ">" + now;
        try (Cursor k = c.getContentResolver().query(u.build(), sp, where, null, CalendarContract.Instances.BEGIN + " ASC")) {
            if (k == null) return;
            String allDayTitle = null; long allDayStart = 0;
            while (k.moveToNext()) {
                boolean allDay = k.getInt(3) == 1;
                if (allDay) { if (allDayTitle == null) { allDayTitle = k.getString(0); allDayStart = k.getLong(1); } continue; }
                status.eventTitle = k.getString(0) == null ? "" : k.getString(0);
                status.eventStart = k.getLong(1); status.eventEnd = k.getLong(2); status.eventAllDay = false;
                return;
            }
            if (allDayTitle != null) { status.eventTitle = allDayTitle; status.eventStart = allDayStart; status.eventAllDay = true; }
        } catch (Exception ignored) { }
    }

    /**
     * Weather from /sdcard/MP02/weather.txt, written by repunkt's Weather app:
     * "time=<ms>", "now=3°, overcast", "now.code=<WMO code>". Older than 3 hours: none.
     */
    void weather() {
        status.degrees = null;
        File f = new File(new File(Environment.getExternalStorageDirectory(), "MP02"), "weather.txt");
        if (!f.canRead()) return;
        long time = 0; String now = null; int code = -1;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
            for (String z; (z = r.readLine()) != null; ) {
                if (z.startsWith("time=")) time = Long.parseLong(z.substring(5).trim());
                else if (z.startsWith("now=")) now = z.substring(4);
                else if (z.startsWith("now.code=")) code = Integer.parseInt(z.substring(9).trim());
            }
        } catch (Exception e) { return; }
        if (now == null || System.currentTimeMillis() - time > 3 * 3600000L) return;
        int k = now.indexOf(',');
        status.degrees = (k > 0 ? now.substring(0, k) : now).trim();
        status.weatherCode = code;
    }

    // ---------- Status menu: choose the idle screen ----------

    @Override void statusExtra(List<Ui.Item> it) {
        String[] n = getResources().getStringArray(R.array.face_names);
        int g = face();
        it.add(new Ui.Item(getString(R.string.face_is, n[g]), getString(R.string.face_next, n[(g + 1) % n.length]), "face"));
    }

    @Override boolean statusToggle(String k) {
        if (!"face".equals(k)) return false;
        home.edit().putInt("face", (face() + 1) % Faces.COUNT).commit();
        clock.invalidate();
        return true;
    }
}
