package com.repunkt.bold;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;
import com.repunkt.ui.Ui;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * App grid after the design template (01-drawer, 02-context, 03-index): pages with fixed 3×2 slots, header with
 * title and "01 / 04", fixed bar 7 ← · 8 search · 9 →. Only the selected tile is a bright field.
 * Plus the states Options (#), Move, Index (0) and Search (8, T9). Draws in 320×240 and scales.
 * Keys and actions live in Launcher (gridKey); here only state and drawing.
 */
final class Grid extends View {
    // template colours; the background follows the colour scheme (Punkt green, black, bright = inverted)
    static final int FG = 0xffeeeeee, SEC = 0xffaaaaaa, TER = 0xff888888, LINE = 0xff333333, LINE2 = 0xff444444,
        FOCUS = 0xffefefeb, ON_FOCUS = 0xff111111, ACCENT = 0xffffb157, SURFACE = 0xff191919;
    static final int PER_PAGE = 6;
    static final float NAME = 18, ICON = 32; // chosen on the device (template: 14 / 32)

    static final int TILES = 0, OPTIONS = 1, MOVE = 2, INDEX = 3, SEARCH = 4;

    /** One tile: app, name, counter, favourite. */
    static final class Tile {
        final Menu.Entry e;
        final String name;
        final int counter;
        final boolean fav;
        Tile(Menu.Entry e, String name, int counter, boolean fav) { this.e = e; this.name = name; this.counter = counter; this.fav = fav; }
    }

    int mode = TILES;
    final List<Tile> slots = new ArrayList<>(); // fixed slots, null = empty
    int focus;            // slot in the grid (never on an empty one)
    int optFocus;         // options: 0–3
    int target;             // move: target slot (may be empty)
    int indexFocus;       // index: page (or the tile "Hidden" = pages())
    int hiddenCount;        // number of hidden apps (index)
    String search = "";    // search: typed digits
    final List<Tile> matches = new ArrayList<>();
    int matchFocus;
    String title = "APPLICATIONS";
    String[] texts = {};  // options, index, search: translated texts (set by Launcher)
    private String message;
    private long messageUntil;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface normal = Ui.FONT, narrow;
    private final Map<Integer, Drawable> icons = new HashMap<>();

    Grid(Context c) {
        super(c);
        Typeface s = Typeface.create("sans-serif-condensed", Typeface.NORMAL);
        narrow = s != null ? s : normal;
        setFocusable(true);
        setDefaultFocusHighlightEnabled(false);
    }

    // ---------- grid ----------

    void set(List<Tile> l) {
        slots.clear(); slots.addAll(l);
        focus = occupied(Math.max(0, Math.min(focus, slots.size() - 1)), 1);
        invalidate();
    }

    int page() { return (mode == MOVE ? target : focus) / PER_PAGE; }
    int pages() { return Math.max(1, (slots.size() + PER_PAGE - 1) / PER_PAGE); }
    Tile current() { return focus >= 0 && focus < slots.size() ? slots.get(focus) : null; }

    /** Next occupied slot from i in direction d (i itself counts); -1 if none. */
    int occupied(int i, int d) {
        for (int j = i; j >= 0 && j < slots.size(); j += d) if (slots.get(j) != null) return j;
        if (d > 0) for (int j = i - 1; j >= 0; j--) if (slots.get(j) != null) return j;
        return -1;
    }

    /** ▲/▼: row by row through the occupied slots, across pages; at the end it stays put. */
    void move(int d) {
        if (mode == MOVE) {
            int max = (pages() + 1) * PER_PAGE - 1; // a new page is allowed
            target = Math.max(0, Math.min(max, target + d));
        } else if (mode == OPTIONS) optFocus = Math.max(0, Math.min(3, optFocus + d));
        else if (mode == INDEX) indexFocus = Math.max(0, Math.min(pages(), indexFocus + d));
        else if (mode == SEARCH) matchFocus = Math.max(0, Math.min(Math.min(PER_PAGE, matches.size()) - 1, matchFocus + d));
        else {
            for (int j = focus + d; j >= 0 && j < slots.size(); j += d) if (slots.get(j) != null) { focus = j; break; }
        }
        message = null;
        invalidate();
    }

    /** 7/9: switch page, wrapping at the edge; same slot if occupied, otherwise the first occupied of the page. */
    void flip(int d) {
        if (mode == INDEX) {
            int n = pages() + 1, s = indexFocus / 4 + d, ns = (n + 3) / 4;
            s = (s % ns + ns) % ns;
            indexFocus = Math.min(n - 1, s * 4 + indexFocus % 4);
        } else if (mode == MOVE) {
            int ns = pages() + 1, s = ((target / PER_PAGE + d) % ns + ns) % ns;
            target = s * PER_PAGE + target % PER_PAGE;
        } else {
            int ns = pages(), s = ((page() + d) % ns + ns) % ns;
            int i = s * PER_PAGE + focus % PER_PAGE;
            if (i >= slots.size() || slots.get(i) == null) {
                i = -1;
                for (int j = s * PER_PAGE; j < Math.min(slots.size(), s * PER_PAGE + PER_PAGE); j++) if (slots.get(j) != null) { i = j; break; }
            }
            if (i >= 0) focus = i;
        }
        message = null;
        invalidate();
    }

    /** Tile n (0–5) of the visible page, or null. */
    Tile tile(int n) {
        int i = page() * PER_PAGE + n;
        return i < slots.size() ? slots.get(i) : null;
    }

    void flash(String s) {
        message = s; messageUntil = SystemClock.uptimeMillis() + 2200;
        invalidate();
        postDelayed(this::invalidate, 2250);
    }

    // ---------- search (T9) ----------

    static char t9(char c) {
        c = Character.toLowerCase(c);
        if (c >= '0' && c <= '9') return c;
        String g = "abc2def3ghi4jkl5mno6pqrs7tuv8wxyz9";
        int i = g.indexOf(c);
        if (i < 0) return 0;
        for (int j = i; j < g.length(); j++) if (Character.isDigit(g.charAt(j))) return g.charAt(j);
        return 0;
    }

    /** Does the digit sequence match the start of the name or one of its words? */
    static boolean matchesT9(String name, String digits) {
        String n = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        StringBuilder t = new StringBuilder();
        for (char c : n.toCharArray()) { char d = t9(c); t.append(d == 0 ? ' ' : d); }
        String s = t.toString();
        if (s.replace(" ", "").startsWith(digits)) return true;
        for (String w : s.split(" ")) if (w.startsWith(digits)) return true;
        return false;
    }

    void runSearch(List<Tile> all) {
        matches.clear();
        if (!search.isEmpty()) for (Tile k : all) if (k != null && matchesT9(k.name, search)) matches.add(k);
        matchFocus = 0;
        invalidate();
    }

    Tile currentMatch() { return matchFocus < matches.size() ? matches.get(matchFocus) : null; }

    // ---------- icons ----------

    /** Line icon for known apps; 0 = none (then the initial letter in a circle). */
    static int icon(String pkg) {
        switch (pkg) {
            case "de.schlenstedt.mp02.telefon": case "com.android.dialer": return R.drawable.ic_phone;
            case "com.repunkt.chat": return R.drawable.ic_chat;
            case "de.schlenstedt.mp02.nachrichten": case "com.android.mms": return R.drawable.ic_sms;
            case "de.schlenstedt.mp02.kontakte": case "com.android.contacts": return R.drawable.ic_contacts;
            case "de.schlenstedt.mp02.kalender": case "ch.punkt.mp02.calendar": return R.drawable.ic_calendar;
            case "de.schlenstedt.mp02.wetter": return R.drawable.ic_weather;
            case "de.schlenstedt.mp02.karte": return R.drawable.ic_maps;
            case "de.schlenstedt.mp02.wecker": case "com.android.deskclock": return R.drawable.ic_alarm;
            case "de.schlenstedt.mp02.notizen": return R.drawable.ic_notes;
            case "com.android.simnote": return R.drawable.ic_simnote;
            case "de.schlenstedt.mp02.diktat": return R.drawable.ic_dictation;
            case "de.schlenstedt.mp02.fokus": return R.drawable.ic_focus;
            case "de.schlenstedt.mp02.hoeren": case "de.schlenstedt.mp02.listen": return R.drawable.ic_listen;
            case "de.schlenstedt.mp02.codes": return R.drawable.ic_codes;
            case "de.schlenstedt.mp02.tickets": return R.drawable.ic_tickets;
            case "de.schlenstedt.mp02.karten": return R.drawable.ic_cards;
            case "de.schlenstedt.mp02.frage": return R.drawable.ic_ask;
            case "de.schlenstedt.mp02.helfer": return R.drawable.ic_settings;
            case "com.android.settings": return R.drawable.ic_system;
            case "com.android.calculator2": return R.drawable.ic_calculator;
            case "com.android.gallery3d": return R.drawable.ic_gallery;
            case "com.repunkt.music": case "com.android.music": return R.drawable.ic_music;
            case "at.bitfire.davdroid": return R.drawable.ic_sync;
            case "org.fdroid.fdroid": return R.drawable.ic_store;
            case "ch.punkt.mp02.appmgr": return R.drawable.ic_apps;
            case "com.iqqijni.dv12key": return R.drawable.ic_keyboard;
        }
        return 0;
    }

    static void drawIcon(Context ctx, Map<Integer, Drawable> cache, Canvas c, int id, float cx, float cy, float s, int color) {
        Drawable d = cache.get(id);
        if (d == null) { d = ctx.getDrawable(id).mutate(); cache.put(id, d); }
        d.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        d.setBounds(Math.round(cx - s / 2), Math.round(cy - s / 2), Math.round(cx + s / 2), Math.round(cy + s / 2));
        d.draw(c);
    }
    private void icon(Canvas c, int id, float cx, float cy, float s, int color) { drawIcon(getContext(), icons, c, id, cx, cy, s, color); }

    /** App icon, otherwise the initial letter in a circle at the same stroke width. */
    private void appIcon(Canvas c, Tile k, float cx, float cy, float s, int color) {
        int id = k.e == null ? 0 : icon(k.e.pkg);
        if (id != 0) { icon(c, id, cx, cy, s, color); return; }
        float r = s * 0.42f;
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(s / 12f); p.setColor(color);
        c.drawCircle(cx, cy, r, p);
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(normal); p.setTextSize(s * 0.5f);
        String b = k.name.isEmpty() ? "?" : k.name.substring(0, 1).toUpperCase(Locale.getDefault());
        c.drawText(b, cx - p.measureText(b) / 2, cy + s * 0.18f, p);
    }

    // ---------- drawing ----------

    private void text(Canvas c, String s, float x, float y, float size, int color, float spacing, int align) {
        p.setTypeface(normal); p.setTextSize(size); p.setColor(color); p.setLetterSpacing(spacing / size);
        float w = p.measureText(s);
        c.drawText(s, align == 0 ? x : align == 1 ? x - w / 2 : x - w, y, p);
        p.setLetterSpacing(0);
    }

    private void line(Canvas c, float y, int color) { p.setColor(color); c.drawRect(12, y, 308, y + 1, p); }

    private void header(Canvas c, String left, String right) {
        text(c, left.toUpperCase(Locale.getDefault()), 14, 21, 12, SEC, 2, 0);
        text(c, right.toUpperCase(Locale.getDefault()), 306, 21, 12, SEC, 0, 2);
        line(c, 32, LINE);
    }

    static String two(int n) { return n < 10 ? "0" + n : String.valueOf(n); }

    @Override protected void onDraw(Canvas c) {
        float sk = getWidth() / 320f;
        c.save();
        c.scale(sk, sk);
        c.drawColor(Ui.BG);
        switch (mode) {
            case OPTIONS: drawOptions(c); break;
            case INDEX: index(c); break;
            case SEARCH: search(c); break;
            default: drawTiles(c);
        }
        c.restore();
    }

    private String t(int i, String fallback) { return i < texts.length && texts[i] != null ? texts[i] : fallback; }

    /** Footer bar 7 ← · 8 search · 9 →, or a message in its place. */
    private void bar(Canvas c, String center) {
        line(c, 194, LINE2);
        String m = message != null && SystemClock.uptimeMillis() < messageUntil ? message : null;
        if (m != null) {
            p.setTypeface(normal); p.setTextSize(13);
            String s = Ui.fit(p, m, 290);
            text(c, s, 160, 219, 13, FG, 0, 1);
            return;
        }
        text(c, "7", 15, 219, 12, 0xff777777, 0, 0);
        icon(c, R.drawable.ic_left, 42, 214, 17, FG);
        text(c, "9", 274, 219, 12, 0xff777777, 0, 0);
        icon(c, R.drawable.ic_right, 299, 214, 17, FG);
        if (center == null) {
            text(c, "8", 138, 219, 12, 0xff777777, 0, 0);
            icon(c, R.drawable.ic_search, 164, 215, 15, FG);
        } else text(c, center, 160, 219, 12, SEC, 1, 1);
    }

    private void tile(Canvas c, Tile k, int number, float x, float y, boolean f, boolean raised) {
        int tk = f ? ON_FOCUS : FG;
        if (f) { p.setColor(FOCUS); c.drawRoundRect(new RectF(x, y, x + 96, y + 72), 3, 3, p); }
        if (raised && !f) { // while moving: the origin outlined with a dashed border
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1); p.setColor(TER);
            p.setPathEffect(new android.graphics.DashPathEffect(new float[]{3, 3}, 0));
            c.drawRoundRect(new RectF(x + 0.5f, y + 0.5f, x + 95.5f, y + 71.5f), 3, 3, p);
            p.setPathEffect(null); p.setStyle(Paint.Style.FILL);
        }
        if (number > 0) text(c, String.valueOf(number), x + 8, y + 16, 11, f ? 0xff666666 : TER, 0, 0);
        if (k == null) return;
        appIcon(c, k, x + 48, y + 24, ICON, raised && !f ? TER : tk);
        p.setTypeface(normal); p.setTextSize(NAME);
        if (p.measureText(k.name) > 88) p.setTypeface(narrow); // long names: first condensed, then clip
        String nm = Ui.fit(p, k.name, 88);
        p.setColor(raised && !f ? TER : tk);
        c.drawText(nm, x + 48 - p.measureText(nm) / 2, y + 63, p);
        if (k.counter > 0) {
            String z = k.counter > 99 ? "99+" : String.valueOf(k.counter);
            p.setTypeface(normal); p.setTextSize(11);
            float zw = p.measureText(z), bw = Math.max(16, zw + 8), bx = x + 85 - bw / 2;
            p.setColor(f ? ON_FOCUS : ACCENT);
            c.drawRoundRect(new RectF(bx, y + 4, bx + bw, y + 20), 8, 8, p);
            p.setColor(f ? 0xffffffff : ON_FOCUS);
            c.drawText(z, bx + (bw - zw) / 2, y + 16, p);
        } else if (k.fav) icon(c, R.drawable.ic_star, x + 85, y + 12, 12, f ? 0xff666666 : SEC);
    }

    private void drawTiles(Canvas c) {
        boolean moving = mode == MOVE;
        int pages = moving ? pages() + 1 : pages();
        header(c, moving ? t(4, "Move application") : title, two(page() + 1) + " / " + two(pages));
        int start = page() * PER_PAGE;
        for (int n = 0; n < PER_PAGE; n++) {
            int i = start + n;
            Tile k = i < slots.size() ? slots.get(i) : null;
            float x = 12 + (n % 3) * 100, y = 39 + (n / 3) * 77;
            if (moving) {
                Tile source = slots.get(focus);
                if (i == target) tile(c, source, n + 1, x, y, true, false);
                else tile(c, i == focus ? (target < slots.size() ? slots.get(target) : null) : k, n + 1, x, y, false, i == focus); // origin: what moves there
            } else if (k != null || i < slots.size()) tile(c, k, k == null ? 0 : n + 1, x, y, i == focus, false);
        }
        if (slots.isEmpty()) text(c, t(9, "No applications"), 160, 120, 14, SEC, 0, 1);
        bar(c, moving ? t(5, "OK  PLACE") : null);
    }

    private void drawOptions(Canvas c) {
        Tile k = current();
        text(c, t(0, "Application options").toUpperCase(Locale.getDefault()), 16, 22, 12, TER, 2, 0);
        if (k != null) {
            p.setTypeface(normal); p.setTextSize(25);
            text(c, Ui.fit(p, k.name, 288), 16, 57, 25, FG, 0, 0);
        }
        p.setColor(0xff555555); c.drawRect(16, 70, 304, 71, p);
        String[] rows = {k != null && k.fav ? t(6, "Remove from favourites") : t(1, "Add to favourites"), t(2, "Move application"),
            t(3, "Hide application"), t(7, "App information")};
        for (int i = 0; i < 4; i++) {
            float y = 80 + 37 * i;
            boolean f = i == optFocus;
            if (f) { p.setColor(FG); c.drawRoundRect(new RectF(10, y, 310, y + 34), 2, 2, p); }
            text(c, String.valueOf(i + 1), 22, y + 23, 13, f ? 0xff555555 : 0xff777777, 0, 0);
            p.setTextSize(17);
            text(c, Ui.fit(p, rows[i], 260), 48, y + 23, 17, f ? ON_FOCUS : FG, 0, 0);
        }
    }

    private void index(Canvas c) {
        int n = pages() + 1, page = indexFocus / 4, ns = (n + 3) / 4;
        header(c, t(8, "Library"), t(10, "Index"));
        for (int j = 0; j < 4; j++) {
            int i = page * 4 + j;
            if (i >= n) break;
            float x = 12 + (j % 2) * 150, y = 40 + (j / 2) * 77;
            boolean f = i == indexFocus;
            p.setColor(f ? 0xffefefed : SURFACE);
            c.drawRoundRect(new RectF(x, y, x + 144, y + 72), 2, 2, p);
            int a = f ? ON_FOCUS : FG, b = f ? 0xff555555 : SEC;
            String title, unter;
            if (i < pages()) {
                StringBuilder s = new StringBuilder();
                int count = 0;
                for (int q = i * PER_PAGE; q < Math.min(slots.size(), i * PER_PAGE + PER_PAGE); q++) {
                    Tile k = slots.get(q);
                    if (k == null) continue;
                    count++;
                    if (s.length() > 0) s.append(", ");
                    s.append(k.name);
                }
                title = s.toString();
                unter = String.format(t(11, "%d apps"), count);
            } else { title = t(12, "Hidden & system"); unter = String.format(t(11, "%d apps"), hiddenCount); }
            text(c, two(i + 1), x + 9, y + 17, 11, b, 0, 0);
            p.setTypeface(normal); p.setTextSize(15);
            text(c, Ui.fit(p, title, 128), x + 9, y + 40, 15, a, 0, 0);
            text(c, unter, x + 9, y + 59, 12, b, 0, 0);
        }
        line(c, 194, LINE2);
        String m = message != null && SystemClock.uptimeMillis() < messageUntil ? message : null;
        if (m != null) { text(c, m, 160, 219, 13, FG, 0, 1); return; }
        text(c, "7 ←", 15, 219, 12, SEC, 0, 0);
        text(c, "→ 9", 305, 219, 12, SEC, 0, 2);
        float x0 = 160 - (ns - 1) * 5;
        for (int s = 0; s < ns; s++) { p.setColor(s == page ? FG : LINE2); c.drawCircle(x0 + s * 10, 215, 2.7f, p); }
    }

    private void search(Canvas c) {
        StringBuilder z = new StringBuilder();
        for (char ch : search.toCharArray()) { if (z.length() > 0) z.append(' '); z.append(ch); }
        header(c, t(13, "Search"), z.length() == 0 ? "_" : z.toString());
        if (search.isEmpty()) text(c, t(14, "Type the name with 2–9"), 160, 118, 15, SEC, 0, 1);
        else if (matches.isEmpty()) text(c, t(15, "No match"), 160, 118, 15, SEC, 0, 1);
        for (int n = 0; n < Math.min(PER_PAGE, matches.size()); n++)
            tile(c, matches.get(n), 0, 12 + (n % 3) * 100, 39 + (n / 3) * 77, n == matchFocus, false);
        line(c, 194, LINE2);
        String m = message != null && SystemClock.uptimeMillis() < messageUntil ? message : null;
        text(c, m != null ? m : t(16, "BACK  DELETE  ·  OK  OPEN"), 160, 219, 12, m != null ? FG : SEC, m != null ? 0 : 1, 1);
    }
}
