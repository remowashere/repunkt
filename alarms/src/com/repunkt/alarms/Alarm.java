package com.repunkt.alarms;

import java.util.Calendar;
import java.util.Locale;
import org.json.JSONObject;

/**
 * One alarm: a wall-clock time, the days it repeats on (none = once), and how it rings.
 *
 * Days are a bit set, Monday = bit 0 … Sunday = bit 6. A one-off alarm (days == 0) also keeps the
 * absolute moment it will ring in {@link #at}, fixed when it is switched on, so that after a reboot
 * we can tell whether it already passed (and was missed) instead of quietly moving it to tomorrow.
 */
final class Alarm {
    static final int WEEKDAYS = 0x1f, WEEKEND = 0x60, EVERY_DAY = 0x7f;
    static final String[] DAY = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

    int id, hour, minute, days;
    String label = "";
    boolean on = true;
    String sound = "";       // ringtone URI; "" = the system's default alarm sound
    String soundName = "";   // its title, cached for the list ("" = default)
    boolean vibrate = true;
    int snooze = 9;          // minutes
    long at;                 // one-off alarms that are on: the moment they ring (ms); 0 otherwise

    boolean once() { return days == 0; }

    /** Bit for a java.util.Calendar day of week (SUNDAY = 1 … SATURDAY = 7). */
    static int bit(int calendarDay) { return 1 << ((calendarDay + 5) % 7); }

    /** The first moment strictly after `from` this alarm's time falls on one of its days (any day if once). */
    long nextAfter(long from) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(from);
        for (int d = 0; d <= 8; d++) {
            Calendar t = (Calendar) c.clone();
            t.add(Calendar.DAY_OF_YEAR, d);
            t.set(Calendar.HOUR_OF_DAY, hour);
            t.set(Calendar.MINUTE, minute);
            t.set(Calendar.SECOND, 0);
            t.set(Calendar.MILLISECOND, 0);
            long ms = t.getTimeInMillis();
            if (ms <= from) continue;
            if (days == 0 || (days & bit(t.get(Calendar.DAY_OF_WEEK))) != 0) return ms;
        }
        return Long.MAX_VALUE;
    }

    /** When it rings next if it is on (one-off: its fixed moment), else Long.MAX_VALUE. */
    long next(long now) {
        if (!on) return Long.MAX_VALUE;
        return once() ? at : nextAfter(now);
    }

    /** Switch on or off; a one-off alarm gets its moment fixed (the next time this clock time comes round). */
    void set(boolean on, long now) {
        this.on = on;
        at = on && once() ? nextAfter(now) : 0;
    }

    String time() { return clock(hour, minute); }

    static String clock(int h, int m) { return String.format(Locale.ROOT, "%02d:%02d", h, m); }

    /** "Once", "Mon–Fri", "Sat–Sun", "Every day" or "Mon, Wed, Fri". */
    static String daysText(int days) {
        if (days == 0) return "Once";
        if (days == EVERY_DAY) return "Every day";
        if (days == WEEKDAYS) return "Mon–Fri";
        if (days == WEEKEND) return "Sat–Sun";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 7; i++) if ((days & (1 << i)) != 0) b.append(b.length() > 0 ? ", " : "").append(DAY[i]);
        return b.toString();
    }

    /** "8 h 12 min", "12 min", "2 d 3 h" until the moment t (minutes rounded up). */
    static String until(long t, long now) {
        long min = (t - now + 59_999) / 60_000;
        if (min <= 0) return "0 min";
        long d = min / 1440, h = (min % 1440) / 60, m = min % 60;
        StringBuilder b = new StringBuilder();
        if (d > 0) b.append(d).append(" d ");
        if (h > 0) b.append(h).append(" h ");
        if (m > 0 && d == 0) b.append(m).append(" min");
        return b.toString().trim();
    }

    JSONObject json() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id).put("hour", hour).put("minute", minute).put("days", days).put("label", label)
             .put("on", on).put("sound", sound).put("soundName", soundName).put("vibrate", vibrate)
             .put("snooze", snooze).put("at", at);
        } catch (Exception ignored) { }
        return o;
    }

    static Alarm from(JSONObject o) {
        Alarm a = new Alarm();
        a.id = o.optInt("id");
        a.hour = o.optInt("hour");
        a.minute = o.optInt("minute");
        a.days = o.optInt("days");
        a.label = o.optString("label", "");
        a.on = o.optBoolean("on", true);
        a.sound = o.optString("sound", "");
        a.soundName = o.optString("soundName", "");
        a.vibrate = o.optBoolean("vibrate", true);
        a.snooze = o.optInt("snooze", 9);
        a.at = o.optLong("at");
        return a;
    }
}
