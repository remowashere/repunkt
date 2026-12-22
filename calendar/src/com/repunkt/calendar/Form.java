package com.repunkt.calendar;

import android.content.SharedPreferences;
import android.text.InputType;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * New and edited events: a list of fields (Ui.Rows), a picker for fixed choices and an edit box.
 *
 * Text (title, location, notes) is typed with the phone's T9 keyboard. Dates and times are typed as
 * plain digits straight on the keypad, with a live preview: "2412" = 24 Dec, "0930" = 09:30.
 * Punkt takes the value, Back deletes a digit and leaves the box when it is empty.
 */
final class Form {
    // fields being edited
    static final int E_TITLE = 0, E_LOC = 1, E_NOTES = 2, E_DATE = 3, E_START = 4, E_END_TIME = 5, E_END_DATE = 6, E_GOTO = 7;
    // pickers
    static final int P_END = 0, P_CAL = 1, P_REM = 2;

    static final int[] REMINDERS = {-1, 0, 5, 15, 30, 60, 1440};
    static final int DEFAULT_REMINDER = 15;
    static final int[] LENGTHS = {15, 30, 45, 60, 90, 120, 180, 240};
    static final int[] DAY_COUNTS = {1, 2, 3, 4, 5, 7, 14};

    final MainActivity a;
    final Ui.Rows form, pick;
    final LinearLayout box;
    final TextView label, digitsView, preview;
    final Input field;

    // the event being made
    long id = -1, origCal = -1;
    String title = "", location = "", notes = "";
    LocalDate date;
    int startMin = 9 * 60, lengthMin = 60, days = 1;
    boolean allDay;
    long calId = -1;
    int reminder = DEFAULT_REMINDER, moreReminders;
    boolean reminderChanged, dirty, external, busy;
    long backArmed;

    int editing, picking;
    final StringBuilder digits = new StringBuilder();
    long lastConfirm;

    Form(MainActivity a) {
        this.a = a;
        float k = Ui.scale(a);
        form = new Ui.Rows(a);
        pick = new Ui.Rows(a);
        label = text(18 * k, Ui.DIM);
        digitsView = text(Ui.FOCUS_T * k, Ui.FG);
        preview = text(Ui.ROW_T * k, Ui.FG);
        preview.setPadding(0, (int) (8 * k), 0, 0);
        field = new Input(a, "");
        field.setHintTextColor(Ui.FAINT);
        // The keypad IME may send Punkt as an editor action instead of a key: both confirm, once.
        field.setOnEditorActionListener((v, action, ev) -> { confirm(); return true; });
        box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.ROW_X - 4, (int) (Ui.HEAD * k * 0.5f), 8, 12);
        box.setBackgroundColor(Ui.BG);
        box.addView(label);
        box.addView(field);
        box.addView(digitsView);
        box.addView(preview);
    }

    private TextView text(float px, int colour) {
        TextView t = new TextView(a);
        t.setTypeface(Ui.FONT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        t.setTextColor(colour);
        t.setSingleLine(true);
        return t;
    }

    SharedPreferences prefs() { return a.getSharedPreferences("calendar", 0); }

    // ---------- starting ----------

    /** A new event on day d; begin/end (ms, 0 = unknown) and title may come from another app. */
    void startNew(LocalDate d, long begin, long end, boolean wholeDay, String t, String loc, String desc) {
        id = -1; origCal = -1;
        title = t == null ? "" : t;
        location = loc == null ? "" : loc;
        notes = desc == null ? "" : desc;
        allDay = wholeDay;
        reminder = DEFAULT_REMINDER; moreReminders = 0; reminderChanged = false; dirty = false;
        if (begin > 0) {
            // all-day: a UTC midnight is the stored form; other apps often send local midnight instead
            date = allDay && begin % 86_400_000L == 0 ? Days.utc(begin) : Days.local(begin);
            startMin = allDay ? 9 * 60 : Days.minuteOfDay(begin);
            long len = end > begin ? (end - begin) / 60_000 : allDay ? 1440 : 60;
            lengthMin = allDay ? 60 : (int) Math.max(5, Math.min(len, 7 * 1440));
            days = allDay ? (int) Math.max(1, len / 1440) : 1;
        } else {
            date = d;
            // today: the next whole hour (until 23:00); another day: 09:00
            int now = Days.minuteOfDay(System.currentTimeMillis());
            startMin = d.equals(Days.today()) && now < 23 * 60 ? (now / 60 + 1) * 60 : 9 * 60;
            lengthMin = 60;
            days = 1;
        }
        calId = defaultCalendar();
        showForm(title.isEmpty() ? 0 : rowCount() - 1);
        if (title.isEmpty()) edit(E_TITLE); // the first thing to do is always the title
    }

    /** Edit stored event e; begin/end of the occurrence that was open. */
    void startEdit(Store.Event e) {
        id = e.id; origCal = e.calId; calId = e.calId;
        title = e.title; location = e.location; notes = e.notes;
        allDay = e.allDay;
        if (allDay) {
            date = Days.utc(e.start);
            days = (int) Math.max(1, ChronoUnit.DAYS.between(date, Days.utc(Math.max(e.start, e.end - 1))) + 1);
            startMin = 9 * 60; lengthMin = 60;
        } else {
            date = Days.local(e.start);
            startMin = Days.minuteOfDay(e.start);
            lengthMin = (int) Math.max(0, (e.end - e.start) / 60_000);
            days = 1;
        }
        reminder = e.reminders.isEmpty() ? -1 : e.reminders.get(0);
        moreReminders = Math.max(0, e.reminders.size() - 1);
        reminderChanged = false; dirty = false;
        showForm(0);
    }

    /** The last calendar chosen, else the writable calendar with the most events. */
    long defaultCalendar() {
        List<Store.Cal> w = a.writable();
        if (w.isEmpty()) return -1;
        long last = prefs().getLong("lastCal", -1);
        for (Store.Cal k : w) if (k.id == last) return last;
        long most = Store.mostUsed(a.getContentResolver(), w);
        return most >= 0 ? most : w.get(0).id;
    }

    // ---------- the field list ----------

    String calName(long id) {
        Store.Cal k = a.cals.get(id);
        return k == null ? a.getString(R.string.no_calendar) : k.name;
    }

    String reminderText(int m) {
        if (m < -1) return "";
        if (m == -1) return a.getString(R.string.rem_none);
        if (m == 0) return a.getString(R.string.rem_start);
        return a.getString(R.string.rem_before, Days.length(m));
    }

    String endText() {
        if (allDay) {
            LocalDate last = date.plusDays(days - 1);
            return days == 1 ? a.getString(R.string.one_day) : Days.dayYear(last) + " · " + Days.length(days * 1440L);
        }
        int end = startMin + lengthMin;
        String s = Days.hm(end) + " · " + Days.length(lengthMin);
        if (end >= 1440) s += " · " + a.getString(R.string.next_day);
        return s;
    }

    int rowCount() { return allDay ? 9 : 10; }

    void showForm(int select) {
        List<Ui.Item> r = new ArrayList<>();
        r.add(new Ui.Item(title.isEmpty() ? a.getString(R.string.add_title) : title, a.getString(R.string.f_title), "title"));
        r.add(new Ui.Item(Days.dayYear(date), a.getString(R.string.f_date), "date"));
        r.add(new Ui.Item(a.getString(allDay ? R.string.all_day : R.string.timed), a.getString(R.string.f_switch), "allday"));
        if (!allDay) r.add(new Ui.Item(Days.hm(startMin), a.getString(R.string.f_start), "start"));
        r.add(new Ui.Item(endText(), a.getString(allDay ? R.string.f_until : R.string.f_end), "end"));
        Store.Cal k = a.cals.get(calId);
        String calSub = a.getString(R.string.f_calendar) + (k != null && !k.account.isEmpty() ? " · " + k.account : "");
        r.add(new Ui.Item(calName(calId), calSub, "cal"));
        String rem = reminderText(reminder) + (moreReminders > 0 && !reminderChanged ? " +" + moreReminders : "");
        r.add(new Ui.Item(rem, a.getString(R.string.f_reminder), "rem"));
        r.add(new Ui.Item(location.isEmpty() ? a.getString(R.string.no_location) : location, a.getString(R.string.f_location), "loc"));
        r.add(new Ui.Item(notes.isEmpty() ? a.getString(R.string.no_notes) : notes, a.getString(R.string.f_notes), "notes"));
        r.add(new Ui.Item(a.getString(R.string.save), a.getString(id < 0 ? R.string.save_new : R.string.save_changes), "save"));
        form.hint = a.getString(id < 0 ? R.string.new_event : R.string.edit_event);
        form.set(r, select);
        a.show(MainActivity.FORM);
    }

    int indexOf(String tag) {
        List<Ui.Item> it = form.items();
        for (int i = 0; i < it.size(); i++) if (tag.equals(it.get(i).tag)) return i;
        return 0;
    }

    void back(String tag) { showForm(indexOf(tag)); }

    void activate() {
        Ui.Item cur = form.current();
        if (cur == null || busy) return;
        switch ((String) cur.tag) {
            case "title": edit(E_TITLE); break;
            case "date": edit(E_DATE); break;
            case "allday": allDay = !allDay; dirty = true; if (allDay) days = 1; back("allday"); break;
            case "start": edit(E_START); break;
            case "end": openPick(P_END); break;
            case "cal": openPick(P_CAL); break;
            case "rem": openPick(P_REM); break;
            case "loc": edit(E_LOC); break;
            case "notes": edit(E_NOTES); break;
            case "save": save(); break;
        }
    }

    // ---------- pickers ----------

    void openPick(int what) {
        picking = what;
        List<Ui.Item> r = new ArrayList<>();
        int sel = 0;
        switch (what) {
            case P_END:
                if (allDay) {
                    for (int n : DAY_COUNTS) {
                        if (n == days) sel = r.size();
                        r.add(new Ui.Item(Days.length(n * 1440L), a.getString(R.string.until_day, Days.day(date.plusDays(n - 1))), n));
                    }
                    r.add(new Ui.Item(a.getString(R.string.end_date), a.getString(R.string.type_date), "type"));
                } else {
                    for (int n : LENGTHS) {
                        if (n == lengthMin) sel = r.size();
                        r.add(new Ui.Item(Days.length(n), a.getString(R.string.until_time, Days.hm(startMin + n)), n));
                    }
                    r.add(new Ui.Item(a.getString(R.string.end_time), a.getString(R.string.type_time), "type"));
                }
                pick.hint = a.getString(allDay ? R.string.f_until : R.string.f_end);
                break;
            case P_CAL:
                for (Store.Cal k : a.writable()) {
                    if (k.id == calId) sel = r.size();
                    r.add(new Ui.Item(k.name, k.account, k.id));
                }
                if (r.isEmpty()) r.add(new Ui.Item(a.getString(R.string.no_writable), a.getString(R.string.no_writable_sub), null));
                pick.hint = a.getString(R.string.f_calendar);
                break;
            case P_REM:
                for (int m : REMINDERS) {
                    if (m == reminder) sel = r.size();
                    r.add(new Ui.Item(reminderText(m), null, m));
                }
                pick.hint = a.getString(R.string.f_reminder);
                break;
        }
        pick.set(r, sel);
        a.show(MainActivity.PICK);
    }

    void picked() {
        Ui.Item cur = pick.current();
        if (cur == null || cur.tag == null) return;
        switch (picking) {
            case P_END:
                if ("type".equals(cur.tag)) { edit(allDay ? E_END_DATE : E_END_TIME); return; }
                if (allDay) days = (Integer) cur.tag; else lengthMin = (Integer) cur.tag;
                dirty = true;
                back("end");
                return;
            case P_CAL:
                calId = (Long) cur.tag; dirty = true;
                back("cal");
                return;
            case P_REM:
                reminder = (Integer) cur.tag; reminderChanged = true; dirty = true;
                back("rem");
        }
    }

    void cancelPick() {
        back(picking == P_END ? "end" : picking == P_CAL ? "cal" : "rem");
    }

    // ---------- the edit box ----------

    boolean digitMode() { return editing >= E_DATE; }

    void edit(int what) {
        editing = what;
        digits.setLength(0);
        field.setText("");
        int text = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        switch (what) {
            case E_TITLE: label.setText(R.string.f_title); field.setInputType(text); field.setText(title); break;
            case E_LOC: label.setText(R.string.f_location); field.setInputType(text | InputType.TYPE_TEXT_FLAG_CAP_WORDS); field.setText(location); break;
            case E_NOTES: label.setText(R.string.f_notes); field.setInputType(text); field.setText(notes); break;
            case E_DATE: label.setText(R.string.type_date_long); break;
            case E_START: label.setText(R.string.type_time_long); break;
            case E_END_TIME: label.setText(R.string.type_end_time); break;
            case E_END_DATE: label.setText(R.string.type_end_date); break;
            case E_GOTO: label.setText(R.string.type_goto); break;
        }
        field.setSelection(field.getText().length());
        boolean d = digitMode();
        field.setVisibility(d ? View.GONE : View.VISIBLE);
        digitsView.setVisibility(d ? View.VISIBLE : View.GONE);
        preview.setVisibility(d ? View.VISIBLE : View.GONE);
        updateDigits();
        a.show(MainActivity.EDIT);
    }

    /** The reference day for typed dates without a year. */
    LocalDate near() { return editing == E_GOTO ? a.focusDay() : date; }

    /** Show the digits typed so far and what they mean. */
    void updateDigits() {
        if (!digitMode()) return;
        String s = digits.toString();
        digitsView.setText(s.isEmpty() ? "_" : s);
        String p;
        switch (editing) {
            case E_DATE: case E_GOTO: case E_END_DATE: {
                LocalDate d = Days.parseDate(s, editing == E_END_DATE ? date : near());
                if (s.isEmpty()) p = a.getString(R.string.example_date);
                else if (d == null) p = "?";
                else if (editing == E_END_DATE && d.isBefore(date)) p = a.getString(R.string.before_start);
                else p = Days.dayFull(d);
                break;
            }
            default: {
                int m = Days.parseTime(s);
                if (s.isEmpty()) p = a.getString(R.string.example_time);
                else if (m < 0) p = "?";
                else if (editing == E_END_TIME) {
                    int len = m - startMin;
                    if (len <= 0) len += 1440;
                    p = Days.hm(m) + " · " + Days.length(len) + (startMin + len >= 1440 ? " · " + a.getString(R.string.next_day) : "");
                } else p = Days.hm(m);
            }
        }
        preview.setText(p);
    }

    /** Punkt in the edit box, by key or by editor action; a double delivery counts once. */
    void confirm() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastConfirm < 400) return;
        lastConfirm = now;
        String v = field.getText().toString().trim();
        String s = digits.toString();
        switch (editing) {
            case E_TITLE: title = v; dirty = true; back("title"); return;
            case E_LOC: location = v; dirty = true; back("loc"); return;
            case E_NOTES: notes = v; dirty = true; back("notes"); return;
            case E_DATE: {
                LocalDate d = Days.parseDate(s, date);
                if (d == null) { a.flash(a.getString(R.string.bad_date)); return; }
                date = d; dirty = true; back("date"); return;
            }
            case E_START: {
                int m = Days.parseTime(s);
                if (m < 0) { a.flash(a.getString(R.string.bad_time)); return; }
                startMin = m; dirty = true; back("start"); return;
            }
            case E_END_TIME: {
                int m = Days.parseTime(s);
                if (m < 0) { a.flash(a.getString(R.string.bad_time)); return; }
                int len = m - startMin;
                if (len <= 0) len += 1440;   // an end before the start is the next day
                lengthMin = len; dirty = true; back("end"); return;
            }
            case E_END_DATE: {
                LocalDate d = Days.parseDate(s, date);
                if (d == null || d.isBefore(date)) { a.flash(a.getString(R.string.bad_date)); return; }
                days = (int) ChronoUnit.DAYS.between(date, d) + 1; dirty = true; back("end"); return;
            }
            case E_GOTO: {
                LocalDate d = Days.parseDate(s, near());
                if (d == null) { a.flash(a.getString(R.string.bad_date)); return; }
                a.openAgenda(d, d, -1);
            }
        }
    }

    void cancelEdit() {
        switch (editing) {
            case E_GOTO: a.show(a.before); return;
            case E_END_TIME: case E_END_DATE: openPick(P_END); return;
            case E_TITLE: if (id < 0 && title.isEmpty() && !dirty) { a.formClosed(); return; } back("title"); return;
            default: back(editing == E_LOC ? "loc" : editing == E_NOTES ? "notes" : editing == E_DATE ? "date" : "start");
        }
    }

    // ---------- saving ----------

    void save() {
        if (title.trim().isEmpty()) { edit(E_TITLE); a.flash(a.getString(R.string.need_title)); return; }
        Store.Cal k = a.cals.get(calId);
        if (k == null || !k.writable()) { openPick(P_CAL); return; }
        final Store.Event e = new Store.Event();
        e.id = id; e.calId = calId; e.title = title.trim(); e.location = location.trim(); e.notes = notes.trim();
        e.allDay = allDay;
        if (allDay) { e.start = Days.utcStart(date); e.end = Days.utcStart(date.plusDays(days)); }
        else { e.start = Days.at(date, startMin); e.end = e.start + lengthMin * 60_000L; }
        // Moving an event to another calendar: a copy in the new one, then delete the old one,
        // so the sync app sees a plain create and delete (CalDAV has no move between collections).
        final boolean move = id >= 0 && origCal >= 0 && origCal != calId;
        final long oldId = id;
        if (move) e.id = -1;
        final int rem = reminder;
        final boolean setRem = reminderChanged || move;
        final LocalDate day = date;
        prefs().edit().putLong("lastCal", calId).apply();
        busy = true;
        form.status(a.getString(R.string.saving));
        a.bg.execute(() -> {
            long got;
            try {
                got = Store.save(a.getContentResolver(), e, rem, setRem);
                if (got >= 0 && move) Store.delete(a.getContentResolver(), oldId);
            } catch (Exception x) { got = -1; }
            final long saved = got;
            a.runOnUiThread(() -> {
                busy = false;
                if (saved < 0) { form.status(a.getString(R.string.save_failed)); return; }
                dirty = false;
                a.saved(saved, day);
            });
        });
    }

    // ---------- keys ----------

    boolean onKeyDown(int c, KeyEvent e) {
        switch (a.mode) {
            case MainActivity.FORM:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: form.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: form.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: activate(); return true;
                    case KeyEvent.KEYCODE_POUND: if (!busy) save(); return true;
                    case KeyEvent.KEYCODE_BACK: {
                        if (busy) return true;
                        long now = android.os.SystemClock.uptimeMillis();
                        if (dirty && now - backArmed > 4000) { backArmed = now; form.status(a.getString(R.string.back_discard)); return true; }
                        a.formClosed();
                        return true;
                    }
                }
                return false;
            case MainActivity.PICK:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: pick.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: pick.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: picked(); return true;
                    case KeyEvent.KEYCODE_BACK: cancelPick(); return true;
                }
                return false;
            case MainActivity.EDIT:
                if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { confirm(); return true; }
                if (digitMode()) {
                    if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) {
                        if (digits.length() < 8) digits.append((char) ('0' + c - KeyEvent.KEYCODE_0));
                        updateDigits();
                        return true;
                    }
                    if (c == KeyEvent.KEYCODE_BACK || c == KeyEvent.KEYCODE_DEL) {
                        if (digits.length() == 0) cancelEdit();
                        else { digits.setLength(digits.length() - 1); updateDigits(); }
                        return true;
                    }
                    return true;
                }
                if (c == KeyEvent.KEYCODE_BACK) {
                    // The MP02 keyboard normally turns Back into "delete" itself; if it reaches us
                    // anyway, delete one character, and leave only when the field is empty.
                    int n = field.getText().length();
                    if (n == 0) cancelEdit();
                    else field.getText().delete(n - 1, n);
                    return true;
                }
                return false;
        }
        return false;
    }
}
