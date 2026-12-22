package com.repunkt.calendar;

import android.Manifest;
import android.accounts.Account;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Events;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Toast;
import com.repunkt.ui.Ui;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Calendar: the phone's own calendar store (what DAVx5 syncs), as an agenda and a month grid.
 *
 * Agenda: today and the coming weeks, a day line above each day's events (all-day ones first).
 *   ▲▼ move, Punkt opens an event, 4/6 previous/next day, 1/3 a week back/ahead, 0 today,
 *   5 new event on that day, # month grid, * menu, Back closes.
 * Month: ▲▼ a week back/ahead, 4/6 a day, 1/3 a month, 0 today, Punkt that day's agenda,
 *   5 new event, # agenda, * menu.
 * Event: details; Punkt on Edit edits, # twice deletes. Repeating events and events in read-only
 *   calendars are shown but not changed here.
 * See Form.java for making and editing events.
 *
 * Other apps can open an event (VIEW content://com.android.calendar/events/<id>) or start a new one
 * (INSERT on Events with title/beginTime/endTime/allDay/eventLocation/description extras).
 */
public class MainActivity extends Activity {
    static final int AGENDA = 0, MONTH = 1, DETAIL = 2, MENU = 3, FORM = 4, PICK = 5, EDIT = 6;
    static final int WINDOW_DAYS = 60;

    final ExecutorService bg = Executors.newSingleThreadExecutor();
    final Handler h = new Handler();
    Ui.Rows agenda, detail, menu;
    MonthView month;
    Form form;
    FrameLayout root;
    int mode = AGENDA, home = AGENDA, before = AGENDA;
    float k;

    Map<Long, Store.Cal> cals = new HashMap<>();
    boolean allowed;

    // agenda state
    LocalDate from, to;          // window shown (inclusive)
    LocalDate pin;               // a day the user asked for: shown even when it has no events
    boolean agendaFromMonth;
    int agendaRun;

    // month state
    LocalDate gridLoaded;
    List<Store.Inst> monthList = new ArrayList<>();
    int monthRun;

    // event detail state
    Store.Event open;
    long openBegin, openEnd;
    boolean openEditable;
    long deleteArmed;

    /** Opened by another app for one event or one new event: close again when that is done. */
    boolean external;

    final ContentObserver changes = new ContentObserver(h) {
        @Override public void onChange(boolean self) {
            h.removeCallbacks(reloadSoon);
            h.postDelayed(reloadSoon, 600); // a sync writes many rows at once
        }
    };
    final Runnable reloadSoon = this::reload;

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        k = Ui.scale(this);
        agenda = new Ui.Rows(this);
        detail = new Ui.Rows(this);
        menu = new Ui.Rows(this);
        month = new MonthView(this);
        form = new Form(this);
        root = new FrameLayout(this);
        for (View v : new View[]{agenda, month, detail, menu, form.form, form.pick})
            root.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(form.box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        show(AGENDA); // one view at a time from the start (an event from another app loads in the background)
        from = to = Days.today();
        allowed = granted();
        if (!allowed) {
            requestPermissions(new String[]{Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR}, 1);
            noAccess();
            return;
        }
        loadCals();
        if (!handle(getIntent())) openAgenda(Days.today(), null, -1);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        if (allowed) handle(i);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        allowed = granted();
        if (!allowed) { noAccess(); return; }
        loadCals();
        if (!handle(getIntent())) openAgenda(Days.today(), null, -1);
        registerObserver();
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        registerObserver();
        if (allowed && (mode == AGENDA || mode == MONTH)) reload(); // a sync may have run meanwhile
    }

    @Override protected void onPause() {
        super.onPause();
        try { getContentResolver().unregisterContentObserver(changes); } catch (Exception ignored) { }
        h.removeCallbacks(reloadSoon);
    }

    @Override protected void onDestroy() { bg.shutdownNow(); super.onDestroy(); }

    boolean granted() {
        return checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED;
    }

    void registerObserver() {
        if (!allowed) return;
        try {
            getContentResolver().unregisterContentObserver(changes);
            getContentResolver().registerContentObserver(CalendarContract.CONTENT_URI, true, changes);
        } catch (Exception ignored) { }
    }

    void noAccess() {
        List<Ui.Item> r = new ArrayList<>();
        r.add(new Ui.Item(getString(R.string.need_access), getString(R.string.need_access_sub), "perm"));
        agenda.hint = "";
        agenda.set(r, 0);
        show(AGENDA);
    }

    void loadCals() {
        try { cals = Store.calendars(getContentResolver()); } catch (Exception e) { cals = new HashMap<>(); }
    }

    List<Store.Cal> writable() {
        List<Store.Cal> r = new ArrayList<>();
        for (Store.Cal c : cals.values()) if (c.writable()) r.add(c);
        return r;
    }

    /** Re-read whatever list or grid is on screen. */
    void reload() {
        if (!allowed) return;
        loadCals();
        if (mode == AGENDA && agenda.size() == 0) return; // first load still running
        if (mode == AGENDA) { Entry e = focused(); loadAgenda(e != null ? e.day : from, e != null ? e.eventId() : -1, 0, false); }
        else if (mode == MONTH) { gridLoaded = null; loadMonth(); }
    }

    // ---------- intents from other apps ----------

    /** Act on VIEW / EDIT / INSERT; false for a plain launch. */
    boolean handle(Intent i) {
        external = false;
        if (i == null || i.getAction() == null) return false;
        String act = i.getAction();
        Uri u = i.getData();
        if (Intent.ACTION_INSERT.equals(act)) {
            external = true;
            long begin = longExtra(i, CalendarContract.EXTRA_EVENT_BEGIN_TIME, "begin");
            long end = longExtra(i, CalendarContract.EXTRA_EVENT_END_TIME, "end");
            boolean allDay = i.getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false);
            form.startNew(Days.today(), begin, end, allDay, i.getStringExtra(Events.TITLE),
                i.getStringExtra(Events.EVENT_LOCATION), i.getStringExtra(Events.DESCRIPTION));
            return true;
        }
        if ((Intent.ACTION_VIEW.equals(act) || Intent.ACTION_EDIT.equals(act)) && u != null
                && "com.android.calendar".equals(u.getAuthority())) {
            List<String> seg = u.getPathSegments();
            if (seg.size() >= 2 && "events".equals(seg.get(0))) {
                long id;
                try { id = Long.parseLong(seg.get(1)); } catch (NumberFormatException e) { return false; }
                external = true;
                openDetail(id, longExtra(i, CalendarContract.EXTRA_EVENT_BEGIN_TIME, "begin"),
                    longExtra(i, CalendarContract.EXTRA_EVENT_END_TIME, "end"), Intent.ACTION_EDIT.equals(act));
                return true;
            }
            if (seg.size() >= 2 && "time".equals(seg.get(0))) { // content://com.android.calendar/time/<ms>
                try {
                    LocalDate d = Days.local(Long.parseLong(seg.get(1)));
                    openAgenda(d, d, -1);
                    return true;
                } catch (NumberFormatException ignored) { }
            }
        }
        return false;
    }

    /** A time extra, sent as long (the standard) or int, under either name. */
    static long longExtra(Intent i, String name, String alt) {
        for (String n : new String[]{name, alt}) {
            Object o = i.getExtras() == null ? null : i.getExtras().get(n);
            if (o instanceof Number) return ((Number) o).longValue();
            if (o instanceof String) try { return Long.parseLong((String) o); } catch (NumberFormatException ignored) { }
        }
        return 0;
    }

    // ---------- screens ----------

    void show(int m) {
        if (m != mode && (m == DETAIL || m == MENU || m == FORM) && (mode == AGENDA || mode == MONTH)) before = mode;
        mode = m;
        agenda.setVisibility(m == AGENDA ? View.VISIBLE : View.GONE);
        month.setVisibility(m == MONTH ? View.VISIBLE : View.GONE);
        detail.setVisibility(m == DETAIL ? View.VISIBLE : View.GONE);
        menu.setVisibility(m == MENU ? View.VISIBLE : View.GONE);
        form.form.setVisibility(m == FORM ? View.VISIBLE : View.GONE);
        form.pick.setVisibility(m == PICK ? View.VISIBLE : View.GONE);
        form.box.setVisibility(m == EDIT ? View.VISIBLE : View.GONE);
        // The keyboard may only be attached to the text field while typing text; otherwise the
        // MP02 keyboard takes keys such as * and # before the app sees them.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        boolean typing = m == EDIT && !form.digitMode();
        form.field.setFocusable(typing);
        form.field.setFocusableInTouchMode(typing);
        if (typing) {
            form.field.requestFocus();
            imm.restartInput(form.field);
            form.field.showKeyboard();
            return;
        }
        form.field.hideKeyboard();
        View f = m == AGENDA ? agenda : m == MONTH ? month : m == DETAIL ? detail : m == MENU ? menu
            : m == FORM ? form.form : m == PICK ? form.pick : form.box;
        f.setFocusable(true);
        f.requestFocus();
        imm.restartInput(f);
    }

    void flash(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    /** The day the user is looking at: the focused agenda day or the month's selected day. */
    LocalDate focusDay() {
        if (mode == MONTH || (before == MONTH && mode != AGENDA)) return month.sel;
        Entry e = focused();
        return e != null ? e.day : Days.today();
    }

    // ---------- agenda ----------

    /** One agenda row: a day line, an event on a day, or "nothing" on a day. */
    static final class Entry {
        final LocalDate day;
        final Store.Inst inst;      // null for a day line or "nothing"
        final boolean header;
        Entry(LocalDate day, Store.Inst inst, boolean header) { this.day = day; this.inst = inst; this.header = header; }
        long eventId() { return inst == null ? -1 : inst.eventId; }
        /** All-day, or a timed event that began on an earlier day: listed before the timed ones. */
        boolean wholeDay() { return inst != null && (inst.allDay || !inst.first.equals(day)); }
    }

    Entry focused() {
        Ui.Item it = agenda.current();
        return it != null && it.tag instanceof Entry ? (Entry) it.tag : null;
    }

    /** Show the agenda from day start (pin = a day to show even if empty), focus on event or on start. */
    void openAgenda(LocalDate start, LocalDate pinDay, long event) {
        if (!allowed) return;
        // Back from the agenda returns to the month when the month (or "go to date" from it) opened it
        if (mode == MONTH || (mode == EDIT && before == MONTH && pinDay != null)) agendaFromMonth = true;
        else if (mode == AGENDA || mode == MENU || mode == EDIT) agendaFromMonth = false;
        LocalDate today = Days.today();
        pin = pinDay;
        // from today; from the day itself when it is in the past or was asked for (month, go to date)
        from = start.isBefore(today) || pinDay != null ? start : today;
        to = from.plusDays(WINDOW_DAYS - 1);
        if (to.isBefore(start)) to = start.plusDays(WINDOW_DAYS - 1);
        home = AGENDA;
        show(AGENDA);
        loadAgenda(start, event, 0, true);
    }

    /**
     * Read the window from..to and list it. Then focus: event on day if given; otherwise, for dir
     * 0 or +1, the first entry on or after day (today: the first that has not ended); for -1 the first
     * entry of the last day on or before day.
     */
    void loadAgenda(LocalDate day, long event, int dir, boolean nowFirst) {
        final int run = ++agendaRun;
        final LocalDate a = from, b = to;
        final Map<Long, Store.Cal> c = cals;
        try {
            bg.execute(() -> {
                List<Store.Inst> got;
                try { got = Store.instances(getContentResolver(), a, b, c); } catch (Exception e) { got = new ArrayList<>(); }
                final List<Store.Inst> list = got;
                runOnUiThread(() -> {
                    if (run != agendaRun) return;
                    List<Ui.Item> items = agendaItems(list, a, b);
                    int sel = pickIndex(items, day, event, dir, nowFirst);
                    agenda.set(items, sel);
                    agenda.status("");
                    agendaHint();
                });
            });
        } catch (Exception ignored) { } // after onDestroy
    }

    List<Ui.Item> agendaItems(List<Store.Inst> list, LocalDate a, LocalDate b) {
        TreeMap<LocalDate, List<Entry>> byDay = new TreeMap<>();
        for (Store.Inst i : list) {
            LocalDate d = i.first.isBefore(a) ? a : i.first;
            LocalDate last = i.last.isAfter(b) ? b : i.last;
            for (; !d.isAfter(last); d = d.plusDays(1)) {
                List<Entry> l = byDay.get(d);
                if (l == null) byDay.put(d, l = new ArrayList<>());
                l.add(new Entry(d, i, false));
            }
        }
        LocalDate today = Days.today();
        if (!today.isBefore(a) && !today.isAfter(b) && !byDay.containsKey(today)) byDay.put(today, new ArrayList<>());
        if (pin != null && !pin.isBefore(a) && !pin.isAfter(b) && !byDay.containsKey(pin)) byDay.put(pin, new ArrayList<>());

        List<Ui.Item> r = new ArrayList<>();
        for (Map.Entry<LocalDate, List<Entry>> me : byDay.entrySet()) {
            LocalDate d = me.getKey();
            List<Entry> l = me.getValue();
            l.sort((x, y) -> {
                if (x.wholeDay() != y.wholeDay()) return x.wholeDay() ? -1 : 1;
                if (x.wholeDay()) return x.inst.title.compareToIgnoreCase(y.inst.title);
                return Long.compare(x.inst.begin, y.inst.begin);
            });
            Ui.Item head = new Ui.Item("— " + Days.dayYear(d), null, new Entry(d, null, true));
            head.right = Days.rel(d);
            r.add(head);
            if (l.isEmpty()) r.add(new Ui.Item(getString(R.string.nothing), getString(R.string.nothing_sub), new Entry(d, null, false)));
            for (Entry e : l) r.add(eventItem(e));
        }
        if (r.isEmpty()) r.add(new Ui.Item(getString(R.string.nothing), getString(R.string.nothing_sub), new Entry(a, null, false)));
        return r;
    }

    Ui.Item eventItem(Entry e) {
        Store.Inst i = e.inst;
        String title = i.title.isEmpty() ? getString(R.string.no_title) : i.title;
        List<String> sub = new ArrayList<>();
        String text;
        if (i.allDay) {
            text = title;
            long n = ChronoUnit.DAYS.between(i.first, i.last) + 1;
            sub.add(n > 1 ? getString(R.string.day_n_of, ChronoUnit.DAYS.between(i.first, e.day) + 1, n) : getString(R.string.all_day));
        } else if (!i.first.equals(e.day)) {
            text = title;  // began on an earlier day
            sub.add(i.last.equals(e.day) ? getString(R.string.until, Days.hm(i.end)) : getString(R.string.all_day));
        } else {
            text = Days.hm(i.begin) + " " + title;
            if (i.last.equals(e.day)) { if (i.end > i.begin) sub.add(getString(R.string.until, Days.hm(i.end))); }
            else sub.add(getString(R.string.until, Days.day(i.last) + " " + Days.hm(i.end)));
        }
        if (!i.location.isEmpty()) sub.add(i.location);
        Store.Cal c = cals.get(i.calId);
        if (c != null && !c.name.isEmpty()) sub.add(c.name);
        return new Ui.Item(text, android.text.TextUtils.join(" · ", sub), e);
    }

    int pickIndex(List<Ui.Item> items, LocalDate day, long event, int dir, boolean nowFirst) {
        if (event >= 0) {
            for (int n = 0; n < items.size(); n++) {
                Entry e = (Entry) items.get(n).tag;
                if (e.eventId() == event && (day == null || e.day.equals(day))) return n;
            }
            for (int n = 0; n < items.size(); n++) if (((Entry) items.get(n).tag).eventId() == event) return n;
        }
        LocalDate today = Days.today();
        if (day == null) day = today;
        if (dir < 0) { // the last day on or before day that has entries
            LocalDate best = null;
            for (Ui.Item it : items) { Entry e = (Entry) it.tag; if (!e.header && !e.day.isAfter(day)) best = e.day; }
            if (best != null) day = best;
        }
        if (nowFirst && day.equals(today)) {
            // today: the next timed event that has not ended; else an all-day one; else the next day
            long now = System.currentTimeMillis();
            int whole = -1;
            for (int n = 0; n < items.size(); n++) {
                Entry e = (Entry) items.get(n).tag;
                if (e.header || e.day.isBefore(today)) continue;
                if (e.day.isAfter(today)) return whole >= 0 ? whole : n;
                if (e.inst == null || e.wholeDay()) { if (whole < 0) whole = n; }
                else if (e.inst.end > now) return n;
            }
            if (whole >= 0) return whole;
        }
        for (int n = 0; n < items.size(); n++) {
            Entry e = (Entry) items.get(n).tag;
            if (!e.header && !e.day.isBefore(day)) return n;
        }
        for (int n = items.size() - 1; n >= 0; n--) if (!((Entry) items.get(n).tag).header) return n;
        return 0;
    }

    /** The bottom line names the focused day, so it is clear even when its day line has scrolled off. */
    void agendaHint() {
        Entry e = focused();
        if (e == null) { agenda.hint = ""; agenda.nudgeHint(); return; }
        String rel = Days.rel(e.day);
        agenda.hint = Days.dayYear(e.day) + (rel.isEmpty() ? "" : " · " + rel) + " · " + getString(R.string.hint_agenda);
        agenda.nudgeHint();
    }

    /** Move by d rows, stepping over the day lines; at either end, read further. */
    void agendaMove(int d) {
        List<Ui.Item> items = agenda.items();
        int n = agenda.selected() + d;
        while (n >= 0 && n < items.size() && ((Entry) items.get(n).tag).header) n += d;
        if (n < 0 || n >= items.size()) { // read 30 days more in that direction
            Entry e = focused();
            if (e == null) return;
            // a year either way is plenty; beyond that use 1/3, the month grid or "go to date"
            if (d > 0 ? to.isAfter(Days.today().plusYears(1)) : from.isBefore(Days.today().minusYears(1))) { agenda.nudgeHint(); return; }
            if (d > 0) to = to.plusDays(30); else from = from.minusDays(30);
            agenda.status(getString(R.string.loading));
            loadAgenda(e.day, e.eventId(), 0, false);
            return;
        }
        agenda.move(n - agenda.selected());
        agendaHint();
    }

    /** Jump to day target (dir +1: first entry on/after it; -1: the last day with entries on/before it). */
    void agendaJump(LocalDate target, int dir) {
        boolean reload = false;
        if (target.isBefore(from)) { from = target.minusDays(dir < 0 ? 30 : 0); reload = true; }
        if (target.isAfter(to.minusDays(1))) { to = target.plusDays(WINDOW_DAYS); reload = true; }
        if (!reload) {
            List<Ui.Item> items = agenda.items();
            int n = pickIndex(items, target, -1, dir, false);
            Entry e = (Entry) items.get(n).tag;
            // nothing found on the right side within the window: widen it and look again
            boolean wrongSide = dir > 0 ? e.day.isBefore(target) : e.day.isAfter(target);
            if (!wrongSide) { agenda.move(n - agenda.selected()); agendaHint(); return; }
            if (dir > 0) to = to.plusDays(WINDOW_DAYS); else from = from.minusDays(30);
        }
        agenda.status(getString(R.string.loading));
        loadAgenda(target, -1, dir, false);
    }

    boolean agendaKey(int c, KeyEvent ev) {
        if (!allowed) { // only the "allow" row is shown
            if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER)
                requestPermissions(new String[]{Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR}, 1);
            else if (c == KeyEvent.KEYCODE_BACK) finish();
            return true;
        }
        Entry e = focused();
        LocalDate day = e != null ? e.day : Days.today();
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: agendaMove(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: agendaMove(1); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                if (e == null) return true;
                if (e.inst == null) newEvent(e.day);
                else openDetail(e.inst.eventId, e.inst.begin, e.inst.end, false);
                return true;
            }
            case KeyEvent.KEYCODE_4: agendaJump(day.minusDays(1), -1); return true;
            case KeyEvent.KEYCODE_6: agendaJump(day.plusDays(1), 1); return true;
            case KeyEvent.KEYCODE_1: agendaJump(day.minusDays(7), 1); return true;
            case KeyEvent.KEYCODE_3: agendaJump(day.plusDays(7), 1); return true;
            case KeyEvent.KEYCODE_0: openAgenda(Days.today(), null, -1); return true;
            case KeyEvent.KEYCODE_5: newEvent(day); return true;
            case KeyEvent.KEYCODE_POUND: openMonth(day); return true;
            case KeyEvent.KEYCODE_STAR: openMenu(); return true;
            case KeyEvent.KEYCODE_BACK:
                if (agendaFromMonth && allowed) { openMonth(month.sel); return true; }
                finish();
                return true;
        }
        return false;
    }

    // ---------- month ----------

    void openMonth(LocalDate d) {
        if (!allowed) return;
        month.sel = d;
        home = MONTH;
        agendaFromMonth = false;
        show(MONTH);
        loadMonth();
    }

    /** Load the events of the days on the grid when the grid changed; then redraw. */
    void loadMonth() {
        LocalDate g = MonthView.gridStart(month.sel);
        if (g.equals(gridLoaded)) { monthFooter(); month.invalidate(); return; }
        gridLoaded = g;
        final int run = ++monthRun;
        final LocalDate a = g, b = MonthView.gridEnd(month.sel);
        final Map<Long, Store.Cal> c = cals;
        monthFooter();
        month.invalidate();
        try {
            bg.execute(() -> {
                List<Store.Inst> got;
                try { got = Store.instances(getContentResolver(), a, b, c); } catch (Exception e) { got = new ArrayList<>(); }
                final List<Store.Inst> list = got;
                runOnUiThread(() -> {
                    if (run != monthRun) return;
                    monthList = list;
                    Map<LocalDate, Integer> n = new HashMap<>();
                    for (Store.Inst i : list)
                        for (LocalDate d = i.first.isBefore(a) ? a : i.first; !d.isAfter(i.last) && !d.isAfter(b); d = d.plusDays(1))
                            n.merge(d, 1, Integer::sum);
                    month.counts = n;
                    monthFooter();
                    month.invalidate();
                });
            });
        } catch (Exception ignored) { }
    }

    /** "Tue 22 Dec · 09:30 Dentist +2": the first timed event of the selected day (else an all-day one). */
    void monthFooter() {
        LocalDate d = month.sel;
        Store.Inst first = null;
        int n = 0;
        for (Store.Inst i : monthList) { // sorted by start
            if (d.isBefore(i.first) || d.isAfter(i.last)) continue;
            n++;
            if (first == null || (whole(first, d) && !whole(i, d))) first = i;
        }
        String s = Days.dayYear(d);
        if (first == null) s += " · " + getString(R.string.nothing).toLowerCase();
        else {
            s += " · " + (whole(first, d) ? "" : Days.hm(first.begin) + " ") + (first.title.isEmpty() ? getString(R.string.no_title) : first.title);
            if (n > 1) s += " +" + (n - 1);
        }
        month.footer = s;
    }

    /** All-day on d, or running since an earlier day. */
    static boolean whole(Store.Inst i, LocalDate d) { return i.allDay || !i.first.equals(d); }

    void monthGo(LocalDate d) {
        month.sel = d;
        loadMonth();
    }

    boolean monthKey(int c) {
        LocalDate s = month.sel;
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: monthGo(s.minusWeeks(1)); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: monthGo(s.plusWeeks(1)); return true;
            case KeyEvent.KEYCODE_4: monthGo(s.minusDays(1)); return true;
            case KeyEvent.KEYCODE_6: monthGo(s.plusDays(1)); return true;
            case KeyEvent.KEYCODE_1: monthGo(s.minusMonths(1)); return true;
            case KeyEvent.KEYCODE_3: monthGo(s.plusMonths(1)); return true;
            case KeyEvent.KEYCODE_0: monthGo(Days.today()); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: openAgenda(s, s, -1); return true;
            case KeyEvent.KEYCODE_5: newEvent(s); return true;
            case KeyEvent.KEYCODE_POUND: openAgenda(s, s, -1); agendaFromMonth = false; return true; // agenda becomes home
            case KeyEvent.KEYCODE_STAR: openMenu(); return true;
            case KeyEvent.KEYCODE_BACK: finish(); return true;
        }
        return false;
    }

    // ---------- menu ----------

    void openMenu() {
        boolean inMonth = mode == MONTH;
        List<Ui.Item> r = new ArrayList<>();
        r.add(new Ui.Item(getString(R.string.new_event), Days.dayYear(focusDay()), "new"));
        r.add(new Ui.Item(getString(inMonth ? R.string.agenda : R.string.month), getString(R.string.key_pound), "toggle"));
        r.add(new Ui.Item(getString(R.string.today), getString(R.string.key_0), "today"));
        r.add(new Ui.Item(getString(R.string.go_to_date), getString(R.string.go_to_date_sub), "goto"));
        r.add(new Ui.Item(getString(R.string.sync_now), getString(R.string.sync_now_sub), "sync"));
        menu.hint = "";
        menu.set(r, 0);
        show(MENU);
    }

    void menuChoose() {
        Ui.Item it = menu.current();
        if (it == null) return;
        LocalDate d = focusDay();
        switch ((String) it.tag) {
            case "new": newEvent(d); break;
            case "toggle": if (before == MONTH) { openAgenda(d, d, -1); agendaFromMonth = false; } else openMonth(d); break;
            case "today": if (before == MONTH) openMonth(Days.today()); else openAgenda(Days.today(), null, -1); break;
            case "goto": form.edit(Form.E_GOTO); break;
            case "sync": syncNow(); show(before); break;
        }
    }

    /** Ask the sync app(s) to sync the shown calendars now. */
    void syncNow() {
        Set<String> done = new HashSet<>();
        for (Store.Cal c : cals.values()) {
            if (!c.sync || c.account.isEmpty() || c.accountType.isEmpty()) continue;
            if (!done.add(c.accountType + "/" + c.account)) continue;
            Bundle x = new Bundle();
            x.putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true);
            x.putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true);
            try { ContentResolver.requestSync(new Account(c.account, c.accountType), CalendarContract.AUTHORITY, x); }
            catch (Exception ignored) { }
        }
        flash(getString(done.isEmpty() ? R.string.sync_none : R.string.sync_started));
    }

    // ---------- event detail ----------

    /** Show event id; begin/end of the occurrence (0 = the stored times). edit: go straight to the form if allowed. */
    void openDetail(long id, long begin, long end, boolean edit) {
        try {
            bg.execute(() -> {
                Store.Event e;
                try { e = Store.event(getContentResolver(), id); } catch (Exception x) { e = null; }
                final Store.Event got = e;
                runOnUiThread(() -> {
                    if (got == null) {
                        if (external) { flash(getString(R.string.gone)); finish(); return; }
                        agenda.status(getString(R.string.gone));
                        return;
                    }
                    open = got;
                    openBegin = begin > 0 ? begin : got.start;
                    openEnd = begin > 0 && end > 0 ? end : begin > 0 ? begin + (got.end - got.start) : got.end;
                    Store.Cal c = cals.get(got.calId);
                    openEditable = !got.recurring && c != null && c.writable();
                    if (edit && openEditable) { form.startEdit(got); return; }
                    showDetail(0);
                });
            });
        } catch (Exception ignored) { }
    }

    void showDetail(int select) {
        Store.Event e = open;
        List<Ui.Item> r = new ArrayList<>();
        String title = e.title.isEmpty() ? getString(R.string.no_title) : e.title;
        String when;
        if (e.allDay) {
            LocalDate a = Days.utc(openBegin), b = openEnd > openBegin ? Days.utc(openEnd - 1) : a;
            when = a.equals(b) ? Days.dayYear(a) : Days.day(a) + " – " + Days.dayYear(b);
            r.add(new Ui.Item(title, overflow(title) ? title + " · " + when : when, null));
            long n = ChronoUnit.DAYS.between(a, b) + 1;
            r.add(new Ui.Item(getString(R.string.all_day), n > 1 ? Days.length(n * 1440) : Days.dayYear(a), null));
        } else {
            LocalDate a = Days.local(openBegin), b = openEnd > openBegin ? Days.local(openEnd - 1) : a;
            when = Days.dayYear(a) + " · " + Days.hm(openBegin) + "–" + Days.hm(openEnd);
            r.add(new Ui.Item(title, overflow(title) ? title + " · " + when : when, null));
            String len = Days.length((openEnd - openBegin) / 60_000);
            r.add(new Ui.Item(Days.hm(openBegin) + " – " + Days.hm(openEnd),
                Days.dayYear(a) + " · " + len + (a.equals(b) ? "" : " · " + getString(R.string.until, Days.dayYear(b))), null));
        }
        if (!e.location.isEmpty())
            r.add(new Ui.Item(e.location, overflow(e.location) ? e.location : getString(R.string.f_location), null));
        Store.Cal c = cals.get(e.calId);
        String cs = getString(R.string.f_calendar) + (c != null && !c.account.isEmpty() ? " · " + c.account : "");
        if (c != null && c.access < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) cs += " · " + getString(R.string.read_only);
        r.add(new Ui.Item(c == null ? getString(R.string.no_calendar) : c.name, cs, null));
        List<String> rem = new ArrayList<>();
        for (int m : e.reminders) rem.add(m < 0 ? getString(R.string.rem_default) : form.reminderText(m));
        r.add(new Ui.Item(rem.isEmpty() ? getString(R.string.rem_none) : android.text.TextUtils.join(", ", rem),
            getString(R.string.f_reminder), null));
        if (e.recurring) r.add(new Ui.Item(getString(R.string.repeats), getString(R.string.repeats_sub), null));
        if (!e.notes.isEmpty()) {
            List<String> lines = wrapLines(e.notes);
            for (int n = 0; n < lines.size(); n++)
                r.add(new Ui.Item(lines.get(n), n == 0 ? getString(R.string.f_notes) : null, null));
        }
        if (openEditable) {
            r.add(new Ui.Item(getString(R.string.edit), getString(R.string.edit_sub), "edit"));
            r.add(new Ui.Item(getString(R.string.delete), getString(R.string.delete_sub), "delete"));
        } else {
            r.add(new Ui.Item(getString(R.string.view_only), getString(e.recurring ? R.string.view_only_repeat : R.string.view_only_cal), null));
        }
        detail.hint = openEditable ? getString(R.string.hint_detail) : "";
        detail.set(r, select);
        deleteArmed = 0;
        show(DETAIL);
    }

    /** True when s does not fit the focused row in large type. */
    boolean overflow(String s) {
        Paint p = new Paint();
        p.setTypeface(Ui.FONT);
        p.setTextSize(Ui.FOCUS_T * k);
        return p.measureText(s) > root.getWidth() - Ui.FOCUS_X - 6;
    }

    /** Notes cut into lines that fit the focused row (a few words each), at most 40. */
    List<String> wrapLines(String text) {
        Paint p = new Paint();
        p.setTypeface(Ui.FONT);
        p.setTextSize(Ui.FOCUS_T * k);
        float w = Math.max(100, (root.getWidth() > 0 ? root.getWidth() : 320) - Ui.FOCUS_X - 8);
        List<String> r = new ArrayList<>();
        for (String para : text.split("\\s*\\n\\s*")) {
            String s = para.trim();
            while (!s.isEmpty() && r.size() < 40) {
                int n = p.breakText(s, true, w, null);
                if (n < s.length()) { int sp = s.lastIndexOf(' ', n); if (sp > 0) n = sp; }
                r.add(s.substring(0, Math.max(1, n)).trim());
                s = s.substring(Math.max(1, n)).trim();
            }
        }
        return r;
    }

    void detailClosed() {
        if (external) { finish(); return; }
        if (before == MONTH) openMonth(month.sel); else { show(AGENDA); reload(); }
    }

    void askDelete() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - deleteArmed > 4000) {
            deleteArmed = now;
            detail.status(getString(R.string.delete_confirm));
            return;
        }
        deleteArmed = 0;
        final long id = open.id;
        final LocalDate day = open.allDay ? Days.utc(openBegin) : Days.local(openBegin);
        try {
            bg.execute(() -> {
                boolean ok;
                try { ok = Store.delete(getContentResolver(), id); } catch (Exception x) { ok = false; }
                final boolean done = ok;
                runOnUiThread(() -> {
                    if (!done) { detail.status(getString(R.string.delete_failed)); return; }
                    flash(getString(R.string.deleted));
                    if (external) { finish(); return; }
                    if (before == MONTH) { gridLoaded = null; openMonth(month.sel); }
                    else { openAgenda(day.isBefore(Days.today()) ? day : Days.today(), null, -1); loadAgenda(day, -1, 1, false); }
                });
            });
        } catch (Exception ignored) { }
    }

    boolean detailKey(int c) {
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: detail.move(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: detail.move(1); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                Ui.Item it = detail.current();
                if (it == null || it.tag == null) return true;
                if ("edit".equals(it.tag)) form.startEdit(open);
                else if ("delete".equals(it.tag)) { deleteArmed = 0; askDelete(); }
                return true;
            }
            case KeyEvent.KEYCODE_POUND: if (openEditable) askDelete(); return true;
            case KeyEvent.KEYCODE_BACK: detailClosed(); return true;
        }
        return false;
    }

    // ---------- form hooks ----------

    void newEvent(LocalDate d) {
        if (writable().isEmpty()) { loadCals(); }
        if (writable().isEmpty()) { flash(getString(R.string.no_writable)); return; }
        form.startNew(d, 0, 0, false, null, null, null);
    }

    /** The form was left without saving. */
    void formClosed() {
        if (external && open == null) { setResult(RESULT_CANCELED); finish(); return; }
        if (open != null && open.id == form.id) { showDetail(0); return; }
        if (before == MONTH) openMonth(month.sel); else show(AGENDA);
    }

    /** The form saved event id on day. */
    void saved(long id, LocalDate day) {
        flash(getString(R.string.saved));
        if (external) { setResult(RESULT_OK, new Intent().setData(ContentUris.withAppendedId(Events.CONTENT_URI, id))); finish(); return; }
        open = null;
        loadCals();
        if (before == MONTH) { gridLoaded = null; openMonth(day); return; }
        LocalDate today = Days.today();
        openAgenda(day.isBefore(today) ? day : today, null, -1);
        loadAgenda(day, id, 0, false); // focus the saved event
    }

    // ---------- keys ----------

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        switch (mode) {
            case FORM: case PICK: case EDIT:
                if (form.onKeyDown(c, e)) return true;
                return super.onKeyDown(c, e);
            case AGENDA: if (agendaKey(c, e)) return true; break;
            case MONTH: if (monthKey(c)) return true; break;
            case DETAIL: if (detailKey(c)) return true; break;
            case MENU:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: menu.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: menu.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: menuChoose(); return true;
                    case KeyEvent.KEYCODE_STAR: case KeyEvent.KEYCODE_BACK: show(before); return true;
                }
                break;
        }
        return super.onKeyDown(c, e);
    }
}
