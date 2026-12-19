package gh.remowashere.bold;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import gh.remowashere.ui.Ui;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The idle screens ("phonefaces") after the templates 04–11: Swiss, Instrument, Daily, Signature, Adaptive, The Gate.
 * Drawn in 320×240 and scaled to the real width; baselines like in the SVGs. Missing data is
 * left out, never invented. The background follows the colour scheme (Punkt green / black / bright = inverted).
 */
final class Faces {
    static final int SWISS = 0, INSTRUMENT = 1, DAILY = 2, SIGNATURE = 3, ADAPTIVE = 4, GATE = 5, COUNT = 6; // Modular (07) left out on purpose: tiles without controls confuse
    static final int FG = 0xffeeeeee, BRIGHT = 0xfff3f3f3, SEC = 0xffaaaaaa, SEC2 = 0xffbbbbbb, TER = 0xff888888, TER2 = 0xff999999,
        LINE = 0xff333333, LINE2 = 0xff444444, ACCENT = 0xffffb157;
    /** An event counts as "soon" (Adaptive) if it starts within this many minutes or is running. */
    static final long SOON = 60 * 60000L;

    /** Everything a face can show; -1 / null = unknown. */
    static final class Status {
        long now;
        boolean h24 = true, charging, airplane, silent, chatPresent, calendarAllowed;
        int battery = -1, bars, calls, sms, chat;
        String net = "", netIssue;
        String degrees; int weatherCode = -1;
        String eventTitle; long eventStart, eventEnd; boolean eventAllDay;
        long alarm; // next alarm (0 = none)

        int unread() { return Math.max(0, chat) + Math.max(0, sms); }

        /** Only for screenshots (DEMO shown on top then): fixed sample values like in the templates. */
        static Status demoValues(Context c) {
            Status s = new Status();
            Calendar k = Calendar.getInstance();
            k.set(2026, Calendar.DECEMBER, 14, 18, 24, 0);
            s.now = k.getTimeInMillis();
            s.h24 = true; s.battery = 76; s.bars = 3; s.net = "4G"; s.chat = 3; s.sms = 1; s.chatPresent = true; s.calendarAllowed = true;
            s.degrees = "4°"; s.weatherCode = 3;
            s.eventTitle = "Dinner with Alex"; s.eventStart = s.now + 36 * 60000L; s.eventEnd = s.eventStart + 7200000L;
            return s;
        }
    }

    final Context ctx;
    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    final Typeface normal = Ui.FONT, light, bold, mono;
    final Map<Integer, Drawable> icons = new HashMap<>();

    Faces(Context c) {
        ctx = c;
        light = Typeface.create("sans-serif-light", Typeface.NORMAL);
        bold = Typeface.create(Ui.FONT, Typeface.BOLD);
        mono = Typeface.MONOSPACE;
    }

    // ---------- helpers ----------

    String s(int id, Object... a) { return a.length == 0 ? ctx.getString(id) : ctx.getString(id, a); }

    /** Text with baseline y; align 0 left, 1 center, 2 right; spacing in px like letter-spacing in the SVG. */
    float text(Canvas c, String t, float x, float y, float size, int color, Typeface tf, float spacing, int align) {
        p.setTypeface(tf); p.setTextSize(size); p.setColor(color); p.setLetterSpacing(spacing / size);
        float w = p.measureText(t);
        // the letter spacing also trails after the last glyph: subtract it for center/right
        float wVisible = spacing != 0 ? w - spacing : w;
        c.drawText(t, align == 0 ? x : align == 1 ? x - wVisible / 2 : x - wVisible, y, p);
        p.setLetterSpacing(0);
        return w;
    }

    float width(String t, float size, Typeface tf, float spacing) {
        p.setTypeface(tf); p.setTextSize(size); p.setLetterSpacing(spacing / size);
        float w = p.measureText(t) - spacing;
        p.setLetterSpacing(0);
        return w;
    }

    String clip(String t, float size, Typeface tf, float b) { p.setTypeface(tf); p.setTextSize(size); return Ui.fit(p, t, b); }

    void line(Canvas c, float x0, float x1, float y, int color) { p.setColor(color); c.drawRect(x0, y, x1, y + 1, p); }

    void icon(Canvas c, int id, float cx, float cy, float g, int color) { Grid.drawIcon(ctx, icons, c, id, cx, cy, g, color); }

    String fmt(String pattern, long t) { return new SimpleDateFormat(pattern, Locale.getDefault()).format(new Date(t)); }
    String upper(String t) { return t.toUpperCase(Locale.getDefault()).replace(".", ""); }

    String hour(Status s) { return fmt(s.h24 ? "H" : "h", s.now); }
    String minute(Status s) { return fmt("mm", s.now); }
    String clockTime(Status s, long t) { return fmt(s.h24 ? "H:mm" : "h:mm a", t); }
    String time(Status s) { return hour(s) + ":" + minute(s); }
    boolean timeSet(Status s) { return s.now > 1704067200000L; } // without network after the launcher: 1970/2018

    /** "MON / 14 DEC", "MON 14 DEC", "Monday, 14 December". */
    String shortDate(Status s, String sep) { return upper(fmt("EEE", s.now)) + sep + upper(fmt("d MMM", s.now)); }
    String longDate(Status s) { return fmt(s(R.string.face_date_long), s.now); }

    /** State top right: "4G · 76%" (or airplane mode / no network). */
    String status(Status s, String sep) {
        String n = s.airplane ? s(R.string.face_airplane) : s.netIssue != null ? upper(s.netIssue) : s.net;
        String a = s.battery >= 0 ? s.battery + "%" + (s.charging ? "+" : "") : "";
        if (n.isEmpty()) return a;
        return a.isEmpty() ? n : n + sep + a;
    }

    /** Signal bars (4 levels) right-aligned up to x, baseline y; returns the width. */
    float bars(Canvas c, Status s, float x, float y, int color, int align) {
        if (s.airplane || s.netIssue != null) return 0;
        for (int i = 0; i < 3; i++) {
            p.setColor(i < Math.min(3, (s.bars * 3 + 3) / 4) ? color : LINE2);
            c.drawRect(x - 15 + i * 5, y - 8, x - 15 + i * 5 + 3, y, p);
        }
        return 17;
    }

    /** Header right: "4G ▮▮▮  76%" (network, bars, battery), right-aligned at x. */
    /** Returns the left edge (for the style glyph). */
    float headerRight(Canvas c, Status s, float x, float y, float g, int color) {
        String a = s.battery >= 0 ? s.battery + "%" + (s.charging ? "+" : "") : "";
        float w = text(c, a, x, y, g, color, normal, 0, 2);
        float xb = x - w - (a.isEmpty() ? 0 : 8);
        if (s.airplane || s.netIssue != null)
            return xb - text(c, s.airplane ? s(R.string.face_airplane) : upper(s.netIssue), xb, y, g, color, normal, 0, 2);
        float left = xb - bars(c, s, xb, y - 1, color, 2);
        if (!s.net.isEmpty()) left = xb - 21 - text(c, s.net, xb - 21, y, g, color, normal, 0, 2);
        return left;
    }

    /** Style (long #): a struck-through bell left of the status top right; x = left edge of the status. */
    void silent(Canvas c, Status s, float x, float y, float g, int color) {
        if (s.silent) icon(c, R.drawable.ic_silent, x - 6 - g / 2, y - g * 0.36f, g + 1, color);
    }

    /** Six dots at the bottom center: "Punkt = apps". */
    void appsMark(Canvas c, int color) {
        p.setColor(color);
        for (int r = 0; r < 2; r++) for (int k = 0; k < 3; k++) c.drawRect(151 + k * 7, 221 + r * 7, 155 + k * 7, 225 + r * 7, p);
    }

    /** Clock without a set time: dashes. */
    String clockText(Status s) { return timeSet(s) ? time(s) : "--:--"; }

    /** Event: "19:00", "Tomorrow 09:00", "All day". */
    String eventTime(Status s) {
        if (s.eventAllDay) return s(R.string.face_all_day);
        Calendar a = Calendar.getInstance(), b = Calendar.getInstance();
        a.setTimeInMillis(s.now); b.setTimeInMillis(s.eventStart);
        String z = clockTime(s, s.eventStart);
        if (s.eventStart <= s.now) return s(R.string.face_now_until, clockTime(s, s.eventEnd));
        return a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR) ? z : s(R.string.face_tomorrow_at, z);
    }

    boolean eventSoon(Status s) { return s.eventTitle != null && !s.eventAllDay && s.eventStart - s.now <= SOON && s.eventEnd > s.now; }

    String inMinutes(Status s) {
        long m = (s.eventStart - s.now + 59999) / 60000;
        return m <= 0 ? s(R.string.face_now) : s(R.string.face_in_min, m);
    }

    /** Rows with unread items: chat, messages, calls (only > 0). */
    List<String[]> inbox(Status s) {
        List<String[]> l = new ArrayList<>();
        if (s.chatPresent && s.chat > 0) l.add(new String[]{s(R.string.face_chat), String.valueOf(s.chat)});
        if (s.sms > 0) l.add(new String[]{s(R.string.face_messages), String.valueOf(s.sms)});
        if (s.calls > 0) l.add(new String[]{s(R.string.face_missed), String.valueOf(s.calls)});
        return l;
    }

    /** One summary line: "3 unread messages" or "2 missed calls"; null = nothing. */
    String summary(Status s) {
        int n = s.unread();
        if (n > 0 && s.calls > 0) return ctx.getResources().getQuantityString(R.plurals.face_notifications, n + s.calls, n + s.calls);
        if (n > 0) return ctx.getResources().getQuantityString(R.plurals.face_unread, n, n);
        if (s.calls > 0) return ctx.getResources().getQuantityString(R.plurals.face_missed_calls, s.calls, s.calls);
        return null;
    }

    static String num(int n) { return n > 99 ? "99+" : n < 10 ? "0" + n : String.valueOf(n); }

    /** Clock as big as possible, but at most maxW wide. */
    float fitSize(String t, float g, Typeface tf, float spacingPerPx, float maxW) {
        float w = width(t, g, tf, spacingPerPx * g);
        return w > maxW ? g * maxW / w : g;
    }

    // ---------- drawing ----------

    void draw(Canvas c, int width, int height, int which, Status s, boolean demo) {
        float sk = width / 320f;
        c.save();
        c.scale(sk, sk);
        c.drawColor(Ui.BG);
        switch (which) {
            case SWISS: swiss(c, s); break;
            case INSTRUMENT: instrument(c, s); break;
            case DAILY: daily(c, s); break;
            case ADAPTIVE: adaptive(c, s); break;
            case GATE: gate(c, s); break;
            default: signature(c, s);
        }
        if (demo) text(c, "DEMO", 160, 10, 8, ACCENT, mono, 1, 1);
        c.restore();
    }

    /** 08-signature: large bold hours, light grey minutes, small colon; two quiet rows. */
    void signature(Canvas c, Status s) {
        text(c, shortDate(s, " / "), 16, 23, 11, TER2, normal, 2, 0);
        silent(c, s, 304 - text(c, status(s, " · "), 304, 23, 11, TER2, normal, 0, 2), 23, 11, TER2);
        String h = timeSet(s) ? hour(s) : "--", m = timeSet(s) ? minute(s) : "--";
        float g = 121, sp = -7f / 121;
        float hw = width(h, g, bold, sp * g), mw = width(m, g, light, sp * g);
        float total = hw + 13 + mw;
        if (total > 300) { g *= 300 / total; hw = width(h, g, bold, sp * g); mw = width(m, g, light, sp * g); }
        float x = 10;
        text(c, h, x, 119, g, FG, bold, sp * g, 0);
        float cx = x + hw + 5 * g / 121;
        p.setColor(FG);
        float q = 5 * g / 121;
        c.drawRect(cx, 119 - 54 * g / 121, cx + q, 119 - 54 * g / 121 + q, p);
        c.drawRect(cx, 119 - 30 * g / 121, cx + q, 119 - 30 * g / 121 + q, p);
        text(c, m, cx + q + 3 * g / 121, 119, g, 0xff73736f, light, sp * g, 0);
        if (!s.h24 && timeSet(s)) text(c, fmt("a", s.now).toUpperCase(Locale.getDefault()), 304, 40, 11, TER2, normal, 1, 2);

        line(c, 16, 304, 139, LINE2);
        // row 1: inbox (messages, otherwise missed calls)
        int n = s.unread();
        if (n > 0 || s.calls > 0) {
            boolean isCall = n == 0;
            icon(c, isCall ? R.drawable.ic_phone : R.drawable.ic_chat, 26, 162, 20, FG);
            text(c, s(isCall ? R.string.face_missed : R.string.face_messages), 47, 167, 16, FG, normal, 0, 0);
            text(c, num(isCall ? s.calls : n), 304, 169, 23, ACCENT, normal, 0, 2);
        } else {
            icon(c, R.drawable.ic_chat, 26, 162, 20, TER);
            text(c, s(R.string.face_nothing_new), 47, 167, 16, TER, normal, 0, 0);
        }
        // row 2: next event with title (Remo, 14.12.: title instead of "Next appointment")
        if (s.eventTitle != null) {
            line(c, 16, 304, 184, LINE);
            icon(c, R.drawable.ic_calendar, 25, 205, 18, SEC2);
            String time = eventTime(s);
            float zw = text(c, time, 304, 210, 14, FG, normal, 0, 2);
            String title = s.eventTitle.trim().isEmpty() ? s(R.string.face_next_appointment) : s.eventTitle.trim();
            text(c, clip(title, 14, normal, 304 - zw - 12 - 47), 47, 210, 14, SEC2, normal, 0, 0);
        }
        p.setColor(0xff777777);
        c.drawRoundRect(new RectF(144, 231, 176, 234), 1.5f, 1.5f, p);
    }

    /** 04-swiss: bars + network, battery symbol, large light clock, date, one summary. */
    void swiss(Canvas c, Status s) {
        if (s.airplane || s.netIssue != null) text(c, s.airplane ? s(R.string.face_airplane) : upper(s.netIssue), 14, 23, 11, FG, normal, 0, 0);
        else {
            float[][] b = {{14, 19, 5}, {19, 16, 8}, {24, 13, 11}, {29, 10, 14}};
            for (int i = 0; i < 4; i++) { p.setColor(i < s.bars ? FG : LINE2); c.drawRect(b[i][0], b[i][1], b[i][0] + 3, b[i][1] + b[i][2], p); }
            if (!s.net.isEmpty()) text(c, s.net, 40, 23, 11, FG, normal, 0, 0);
        }
        if (s.battery >= 0) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1); p.setColor(0xffdddddd);
            c.drawRoundRect(new RectF(269.5f, 12.5f, 292.5f, 23.5f), 2, 2, p);
            p.setStyle(Paint.Style.FILL); p.setColor(s.battery <= 10 && !s.charging ? ACCENT : FG);
            c.drawRect(272, 15, 272 + 16 * Math.max(0, Math.min(100, s.battery)) / 100f, 21, p);
            p.setColor(FG); c.drawRect(294, 16, 296, 20, p);
            silent(c, s, 262 - text(c, s.battery + "%" + (s.charging ? "+" : ""), 262, 22, 11, FG, normal, 0, 2), 22, 11, FG);
        } else silent(c, s, 304, 22, 11, FG);
        String t = clockText(s);
        float g = fitSize(t, 91, light, -6f / 91, 296);
        text(c, t, 12, 117, g, BRIGHT, light, -6f / 91 * g, 0);
        if (timeSet(s)) text(c, clip(longDate(s), 17, normal, 286), 17, 144, 17, SEC, normal, 0, 0);
        String z = summary(s);
        if (z != null) { // without a message the center stays completely empty
            line(c, 17, 303, 166, 0xff404040);
            icon(c, s.unread() > 0 ? R.drawable.ic_chat : R.drawable.ic_phone, 26, 187, 17, FG);
            text(c, clip(z, 14, normal, 255), 45, 192, 14, FG, normal, 0, 0);
            line(c, 17, 303, 213, LINE);
        }
        appsMark(c, SEC);
    }

    /** 05-instrument: monospace, technical header, three readings, status line. */
    void instrument(Canvas c, Status s) {
        int fg2 = 0xfff1f0e9, mid = 0xffc6c6bf, line = 0xff535650;
        text(c, "MP02 / REPUNKT", 14, 23, 12, mid, mono, 2, 0);
        String n = s.airplane ? s(R.string.face_airplane) : s.netIssue != null ? upper(s.netIssue) : s.net;
        float bw = bars(c, s, 306, 22, mid, 2);
        float left = 306 - bw;
        if (!n.isEmpty()) left = 306 - bw - (bw > 0 ? 5 : 0) - text(c, n, 306 - bw - (bw > 0 ? 5 : 0), 23, 12, mid, mono, 0, 2);
        silent(c, s, left, 23, 12, mid);
        line(c, 14, 306, 34, line);
        String t = clockText(s);
        float g = fitSize(t, 79, mono, -7f / 79, 294);
        text(c, t, 12, 108, g, fg2, mono, -7f / 79 * g, 0);
        if (timeSet(s)) text(c, upper(fmt("EEE d MMM yyyy", s.now)), 17, 130, 12, 0xffb9bcb4, mono, 1, 0);
        // three fields
        line(c, 14, 306, 144, line); line(c, 14, 306, 199, line);
        p.setColor(line); c.drawRect(110, 144, 111, 199, p); c.drawRect(210, 144, 211, 199, p);
        int gray = 0xff969991;
        text(c, s(R.string.face_battery), 22, 160, 10, gray, mono, 0, 0);
        text(c, s.battery >= 0 ? s.battery + "%" : "—", 22, 188, 27, s.battery >= 0 && s.battery <= 10 && !s.charging ? ACCENT : fg2, mono, 0, 0);
        int n2 = s.unread() + s.calls;
        text(c, s(R.string.face_inbox), 120, 160, 10, gray, mono, 0, 0);
        text(c, num(n2), 120, 188, 27, n2 > 0 ? 0xffffad55 : fg2, mono, 0, 0);
        // third field: weather; without weather the next alarm; otherwise the signal
        String l3, w3;
        if (s.degrees != null) { l3 = s(R.string.face_outside); w3 = s.degrees + "C"; }
        else if (s.alarm > 0) { l3 = s(R.string.face_alarm); w3 = clockTime(s, s.alarm); }
        else { l3 = s(R.string.face_signal); w3 = s.airplane || s.netIssue != null ? "—" : s.bars * 25 + "%"; }
        text(c, l3, 220, 160, 10, gray, mono, 0, 0);
        text(c, clip(w3, 27, mono, 82), 220, 188, 27, fg2, mono, 0, 0);
        // status line: the most important thing, otherwise "all ok"
        String z; boolean warn = true;
        if (s.airplane) z = s(R.string.face_airplane);
        else if (s.netIssue != null) z = upper(s.netIssue);
        else if (s.battery >= 0 && s.battery <= 10 && !s.charging) z = s(R.string.face_low_battery, s.battery);
        else if (s.charging) { z = s(R.string.face_charging, Math.max(0, s.battery)); warn = false; }
        else if (s.silent) { z = upper(s(R.string.silent_on)); warn = false; }
        else { z = s(R.string.face_all_ok); warn = false; }
        p.setColor(0xff262924); c.drawRect(14, 211, 306, 230, p);
        p.setColor(warn ? ACCENT : 0xffc8c9c0); c.drawCircle(25, 220.5f, 3, p);
        text(c, clip(upper(z), 11, mono, 266), 36, 224, 11, 0xffc8c9c0, mono, 0, 0);
    }

    /** 06-daily: clock, date, weather right, "Up next", messages, APPLICATIONS. */
    void daily(Canvas c, Status s) {
        float bw = bars(c, s, 15 + 17, 22, SEC2, 0);
        String n = s.airplane ? s(R.string.face_airplane) : s.netIssue != null ? upper(s.netIssue) : s.net;
        if (!s.airplane && s.netIssue == null) text(c, n, 15 + bw + 5, 23, 12, SEC2, normal, 0, 0);
        else text(c, n, 15, 23, 12, SEC2, normal, 0, 0);
        silent(c, s, s.battery >= 0 ? 305 - text(c, s.battery + "%" + (s.charging ? "+" : ""), 305, 23, 12, SEC2, normal, 0, 2) : 305, 23, 12, SEC2);
        String t = clockText(s);
        float g = fitSize(t, 70, normal, -4f / 70, s.degrees != null ? 220 : 290);
        text(c, t, 13, 91, g, 0xfff5f5f5, normal, -4f / 70 * g, 0);
        if (timeSet(s)) text(c, clip(longDate(s), 15, normal, s.degrees != null ? 220 : 290), 16, 115, 15, SEC, normal, 0, 0);
        if (s.degrees != null) {
            icon(c, weatherIcon(s.weatherCode), 275, 72, 34, 0xffdddddd);
            text(c, s.degrees, 275, 113, 19, FG, normal, 0, 1);
        }
        line(c, 16, 304, 130, 0xff414141);
        int n2 = s.unread();
        String msgText = n2 > 0 ? ctx.getResources().getQuantityString(R.plurals.face_new_messages, n2, n2)
            : s.calls > 0 ? ctx.getResources().getQuantityString(R.plurals.face_missed_calls, s.calls, s.calls) : null;
        if (s.eventTitle != null) {
            text(c, s(R.string.face_up_next), 16, 149, 10, TER2, normal, 1.6f, 0);
            String zt = eventTime(s);
            float zw = width(zt, 14, normal, 0);
            text(c, clip(s.eventTitle, 18, normal, 288 - zw - 10), 16, 171, 18, FG, normal, 0, 0);
            text(c, zt, 303, 170, 14, SEC2, normal, 0, 2);
            line(c, 16, 304, 184, 0xff414141);
            text(c, msgText != null ? msgText : s(R.string.face_no_new_messages), 16, 203, 13, msgText != null ? FG : TER, normal, 0, 0);
            if (msgText != null) { p.setColor(ACCENT); c.drawCircle(298, 199, 4, p); }
        } else {
            text(c, s(R.string.face_inbox_title), 16, 149, 10, TER2, normal, 1.6f, 0);
            text(c, msgText != null ? msgText : s(R.string.face_no_new_messages), 16, 171, 18, msgText != null ? FG : TER, normal, 0, 0);
            if (msgText != null) { p.setColor(ACCENT); c.drawCircle(298, 166, 4, p); }
        }
        line(c, 16, 304, 214, LINE);
        text(c, s(R.string.face_applications), 160, 231, 10, SEC, normal, 2, 1);
    }

    static int weatherIcon(int code) {
        if (code < 0) return R.drawable.ic_w_cloud;
        if (code == 0) return R.drawable.ic_w_sun;
        if (code <= 2) return R.drawable.ic_w_cloud_sun;
        if (code == 3) return R.drawable.ic_w_cloud;
        if (code == 45 || code == 48) return R.drawable.ic_w_fog;
        if (code >= 51 && code <= 57) return R.drawable.ic_w_drizzle;
        if ((code >= 61 && code <= 67) || (code >= 80 && code <= 82)) return R.drawable.ic_w_rain;
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return R.drawable.ic_w_snow;
        if (code >= 95) return R.drawable.ic_w_storm;
        return R.drawable.ic_w_cloud;
    }

    /** 09–11 adaptive: quiet just the clock; otherwise a compact clock and whatever matters right now. */
    void adaptive(Canvas c, Status s) {
        if (timeSet(s)) text(c, shortDate(s, " "), 16, 23, 11, SEC, normal, 1.5f, 0);
        silent(c, s, headerRight(c, s, 304, 23, 11, SEC), 23, 11, SEC);
        boolean event = eventSoon(s);
        List<String[]> inboxRows = inbox(s);
        String t = clockText(s);
        if (!event && inboxRows.isEmpty()) {
            float g = fitSize(t, 100, light, -6f / 100, 300);
            text(c, t, 160, 145, g, 0xfff2f2f2, light, -6f / 100 * g, 1);
            if (timeSet(s)) text(c, longDate(s), 160, 170, 14, TER, normal, 0, 1);
            appsMark(c, SEC);
            return;
        }
        float g = fitSize(t, 79, normal, -5f / 79, 292);
        text(c, t, 13, 101, g, FG, normal, -5f / 79 * g, 0);
        line(c, 15, 305, 118, LINE2);
        if (event && inboxRows.isEmpty()) {
            text(c, s(R.string.face_up_next) + " · " + inMinutes(s), 15, 139, 10, SEC, normal, 2, 0);
            text(c, clip(s.eventTitle, 23, normal, 290), 15, 171, 23, FG, normal, 0, 0);
            text(c, eventTime(s), 15, 198, 16, ACCENT, normal, 0, 0);
        } else if (event) { // both: one line per kind, the event first
            text(c, s(R.string.face_up_next) + " · " + inMinutes(s), 15, 139, 10, SEC, normal, 2, 0);
            String zt = eventTime(s);
            float zw = width(zt, 19, normal, 0);
            text(c, clip(s.eventTitle, 19, normal, 288 - zw - 12), 16, 166, 19, FG, normal, 0, 0);
            text(c, zt, 303, 166, 19, ACCENT, normal, 0, 2);
            line(c, 15, 305, 178, LINE);
            int n = 0; for (String[] e : inboxRows) n += Integer.parseInt(e[1]);
            text(c, inboxRows.size() == 1 ? inboxRows.get(0)[0] : s(R.string.face_inbox_word), 16, 202, 19, FG, normal, 0, 0);
            text(c, String.valueOf(Math.min(99, n)) + (n > 99 ? "+" : ""), 303, 202, 19, ACCENT, normal, 0, 2);
        } else {
            text(c, s(R.string.face_inbox_title), 15, 139, 10, SEC, normal, 2, 0);
            // at most two lines; with three kinds the last ones combined as "+ More"
            List<String[]> z = new ArrayList<>(inboxRows);
            if (z.size() > 2) {
                int rest = Integer.parseInt(z.get(1)[1]) + Integer.parseInt(z.get(2)[1]);
                z = z.subList(0, 1);
                z = new ArrayList<>(z);
                z.add(new String[]{s(R.string.face_more), String.valueOf(rest)});
            }
            for (int i = 0; i < z.size(); i++) {
                float y = 166 + i * 36;
                if (i == 1) line(c, 15, 305, 178, LINE);
                text(c, z.get(i)[0], 16, y, 19, FG, normal, 0, 0);
                int n = Integer.parseInt(z.get(i)[1]);
                text(c, n > 99 ? "99+" : String.valueOf(n), 303, y, 19, ACCENT, normal, 0, 2);
            }
        }
        appsMark(c, SEC);
    }

    /** The Gate: a quiet "vault" idle screen — large light clock, date, a fine line.
     *  Deliberately minimal (no header/status, Remo's wish for "clean"); the app dots at the bottom like Swiss/Adaptive. */
    void gate(Canvas c, Status s) {
        String t = clockText(s);
        float g = fitSize(t, 110, light, -6f / 110, 300);
        text(c, t, 160, 130, g, BRIGHT, light, -6f / 110 * g, 1);
        if (timeSet(s)) text(c, longDate(s), 160, 158, 14, TER, normal, 0, 1);
        line(c, 120, 200, 178, LINE2);
        appsMark(c, SEC);
    }
}
