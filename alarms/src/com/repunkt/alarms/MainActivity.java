package com.repunkt.alarms;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;

/**
 * Alarms: the list, editing one alarm, and typing a time or a timer length.
 *
 * List:   ▲▼ move · Punkt on/off (or cancel a snooze/timer) · # edit · * new alarm · Back close
 * Edit:   Punkt changes the row (Time, Repeat, Label, Sound, Vibrate, Snooze, Delete) · Back done
 * Time:   type 4 digits ("0645"); Punkt saves, Back deletes a digit (or leaves when empty)
 * Timer:  type h mm ss from the right ("500" = 5 min); Punkt starts
 */
public class MainActivity extends Activity {
    static final int LIST = 0, EDIT = 1, REPEAT = 2, SOUND = 3, CONFIRM = 4, ENTRY = 5, LABEL = 6;
    static final int NEW = 1, TIME = 2, TIMER = 3;   // what the digit entry is for
    static final int[] SNOOZES = {5, 9, 10, 15, 20, 30};

    int mode = LIST;
    final int[] sel = new int[7];
    float k;
    Store st;
    Alarm cur;                // the alarm being edited
    int entryFor;
    final Handler h = new Handler();

    Ui.Rows rows;
    Entry entry;
    LinearLayout box;
    TextView boxTitle;
    Input field;

    List<String[]> sounds;    // [uri, title]; [0] = "" = default
    Ringtone preview;

    final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (mode == LIST) refresh();
            if (mode == ENTRY) entry.invalidate();
            h.postDelayed(this, 1000);
        }
    };

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        k = Ui.scale(this);
        st = Store.get(this);
        rows = new Ui.Rows(this);
        entry = new Entry(this);
        boxTitle = new TextView(this);
        boxTitle.setTypeface(Ui.FONT);
        boxTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * k);
        boxTitle.setTextColor(Ui.DIM);
        field = new Input(this, "Label");
        field.setOnEditorActionListener((v, action, ev) -> { saveLabel(); return true; });
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.ROW_X - 4, (int) (Ui.HEAD * k * 0.6f), 8, 12);
        box.addView(boxTitle);
        box.addView(field);
        FrameLayout root = new FrameLayout(this);
        root.addView(rows);
        root.addView(entry);
        root.addView(box);
        setContentView(root);
        show(LIST);
        extras(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        extras(i);
    }

    /** Opened by ApiActivity: start a new alarm or timer, or point at an alarm. */
    void extras(Intent i) {
        if (i == null) return;
        if (i.getBooleanExtra("new", false)) startEntry(NEW);
        else if (i.getBooleanExtra("timer", false)) startEntry(TIMER);
        else if (i.hasExtra("select")) { Alarm a = st.find(i.getIntExtra("select", -1)); show(LIST); select(a); }
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        st.schedule();           // cheap, and re-arms the system alarm should it have been lost
        if (mode == LIST) refresh();
        h.removeCallbacks(ticker);
        h.post(ticker);
    }

    @Override protected void onPause() {
        super.onPause();
        h.removeCallbacksAndMessages(null);
        stopPreview();
    }

    // ---------- screens ----------

    void show(int m) {
        if (mode != ENTRY && mode != LABEL) sel[mode] = rows.selected();
        mode = m;
        rows.setVisibility(m <= CONFIRM ? View.VISIBLE : View.GONE);
        entry.setVisibility(m == ENTRY ? View.VISIBLE : View.GONE);
        box.setVisibility(m == LABEL ? View.VISIBLE : View.GONE);
        rows.rightBelow = m == EDIT;
        rows.hint = m == LIST ? "Punkt on/off · # edit · * new"
                  : m == EDIT ? "Alarm " + cur.time() + " · Back: done"
                  : m == REPEAT ? "Punkt: toggle · Back: done"
                  : m == SOUND ? "Punkt: choose · Back: keep" : "";
        // Outside the text field the keyboard must let go, or it takes keys such as * and # first.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        field.setFocusable(m == LABEL);
        field.setFocusableInTouchMode(m == LABEL);
        if (m == LABEL) {
            field.requestFocus();
            imm.restartInput(field);
            field.showKeyboard();
        } else {
            field.hideKeyboard();
            View f = m == ENTRY ? entry : rows;
            f.setFocusable(true);
            f.requestFocus();
            imm.restartInput(f);
        }
        if (m <= CONFIRM) rows.set(items(), sel[m]);
    }

    void refresh() { if (mode <= CONFIRM) rows.set(items(), rows.selected()); }

    /** Put the list's selection on this alarm (or pending ring / row tag). */
    void select(Object tag) {
        List<Ui.Item> it = items();
        int s = 0;
        for (int i = 0; i < it.size(); i++) if (it.get(i).tag == tag || (tag != null && tag.equals(it.get(i).tag))) s = i;
        sel[LIST] = s;
        rows.set(it, s);
    }

    static String join(String... parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) if (p != null && !p.isEmpty()) b.append(b.length() > 0 ? " · " : "").append(p);
        return b.toString();
    }

    static String left(long ms) {
        long s = Math.max(0, (ms + 999) / 1000);
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                         : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    List<Ui.Item> items() {
        List<Ui.Item> r = new ArrayList<>();
        long now = System.currentTimeMillis();
        switch (mode) {
            case LIST:
                for (JSONObject p : st.pending) {
                    long at = p.optLong("at");
                    String kind = p.optString("kind"), label = p.optString("label");
                    Ui.Item it;
                    if ("timer".equals(kind)) it = new Ui.Item(left(at - now), join("Timer", label, "rings " + RingService.clock(at), "Punkt: cancel"), p);
                    else if ("test".equals(kind)) it = new Ui.Item("Test ring", join("in " + left(at - now), "Punkt: cancel"), p);
                    else it = new Ui.Item(RingService.clock(at), join("Snoozed", label, "in " + Alarm.until(at, now), "Punkt: cancel"), p);
                    it.right = "timer".equals(kind) ? "timer" : "snooze";
                    r.add(it);
                }
                for (Alarm a : st.alarms) {
                    Ui.Item it = new Ui.Item(a.time(), join(Alarm.daysText(a.days), a.label, a.on ? "in " + Alarm.until(a.next(now), now) : null), a);
                    it.right = a.on ? "on" : "off";
                    r.add(it);
                }
                r.add(new Ui.Item("+ New alarm", "or press * in this list", "new"));
                r.add(new Ui.Item("Timer", "Count down, then ring", "timer"));
                r.add(new Ui.Item("Test ring in 10 s", "Rings like an alarm; lock the phone to try", "test"));
                break;
            case EDIT: {
                r.add(row("Time", cur.time(), "time"));
                r.add(row("Repeat", Alarm.daysText(cur.days), "repeat"));
                r.add(row("Label", cur.label.isEmpty() ? "none" : cur.label, "label"));
                r.add(row("Sound", cur.sound.isEmpty() ? "Default" : cur.soundName, "sound"));
                r.add(row("Vibrate", cur.vibrate ? "on" : "off", "vibrate"));
                r.add(row("Snooze", cur.snooze + " min", "snooze"));
                r.add(new Ui.Item("Delete", null, "delete"));
                break;
            }
            case REPEAT:
                for (int i = 0; i < 7; i++) r.add(row(Alarm.DAY[i], (cur.days & (1 << i)) != 0 ? "✓" : "", i));
                r.add(new Ui.Item("Weekdays", "Mon–Fri", Alarm.WEEKDAYS + 100));
                r.add(new Ui.Item("Weekend", "Sat–Sun", Alarm.WEEKEND + 100));
                r.add(new Ui.Item("Every day", null, Alarm.EVERY_DAY + 100));
                r.add(new Ui.Item("Once", "Rings once, then turns off", 100));
                break;
            case SOUND:
                if (sounds == null) loadSounds();
                for (int i = 0; i < sounds.size(); i++) {
                    String[] s = sounds.get(i);
                    Ui.Item it = new Ui.Item(s[1], i == 0 ? defaultTitle() : null, i);
                    it.right = s[0].equals(cur.sound) ? "✓" : null;
                    r.add(it);
                }
                break;
            case CONFIRM:
                r.add(new Ui.Item("Keep", null, "keep"));
                r.add(new Ui.Item("Delete " + cur.time(), cur.label.isEmpty() ? null : cur.label, "delete"));
                break;
        }
        return r;
    }

    static Ui.Item row(String text, String right, Object tag) {
        Ui.Item it = new Ui.Item(text, null, tag);
        it.right = right;
        return it;
    }

    // ---------- keys ----------

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (mode == ENTRY) return entryKey(code) || super.onKeyDown(code, e);
        if (mode == LABEL) {
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) { saveLabel(); return true; }
            if (code == KeyEvent.KEYCODE_BACK) { show(EDIT); return true; }
            return super.onKeyDown(code, e);
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: if (rows.move(-1)) previewSoon(); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: if (rows.move(1)) previewSoon(); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: choose(); return true;
            case KeyEvent.KEYCODE_POUND:
                if (mode == LIST && rows.current() != null && rows.current().tag instanceof Alarm) {
                    cur = (Alarm) rows.current().tag;
                    sel[EDIT] = 0;
                    show(EDIT);
                } else rows.nudgeHint();
                return true;
            case KeyEvent.KEYCODE_STAR: if (mode == LIST) startEntry(NEW); return true;
            case KeyEvent.KEYCODE_BACK:
                switch (mode) {
                    case LIST: return super.onKeyDown(code, e);
                    case EDIT: show(LIST); select(cur); return true;
                    case SOUND: stopPreview(); show(EDIT); return true;
                    default: show(EDIT); return true;
                }
        }
        return super.onKeyDown(code, e);
    }

    void choose() {
        Ui.Item it = rows.current();
        if (it == null) return;
        Object t = it.tag;
        long now = System.currentTimeMillis();
        switch (mode) {
            case LIST:
                if (t instanceof Alarm) {
                    Alarm a = (Alarm) t;
                    a.set(!a.on, now);
                    st.schedule();
                    refresh();
                    rows.status(a.on ? "On · rings in " + Alarm.until(a.next(now), now) : "Off");
                } else if (t instanceof JSONObject) {
                    st.pending.remove(t);
                    st.schedule();
                    refresh();
                    rows.status("Cancelled");
                } else if ("new".equals(t)) startEntry(NEW);
                else if ("timer".equals(t)) startEntry(TIMER);
                else if ("test".equals(t)) {
                    JSONObject p = st.addPending(now + 10_000, "test", "Test", "", true, 1, -1, 0);
                    st.schedule();
                    select(p);
                    rows.status("Rings in 10 s");
                }
                break;
            case EDIT:
                switch ((String) t) {
                    case "time": startEntry(TIME); break;
                    case "repeat": sel[REPEAT] = 0; show(REPEAT); break;
                    case "label":
                        boxTitle.setText("Label for " + cur.time() + " · Punkt: save");
                        field.setText(cur.label);
                        field.setSelection(field.length());
                        show(LABEL);
                        break;
                    case "sound": {
                        if (sounds == null) loadSounds();
                        int s = 0;
                        for (int i = 0; i < sounds.size(); i++) if (sounds.get(i)[0].equals(cur.sound)) s = i;
                        sel[SOUND] = s;
                        show(SOUND);
                        previewSoon();
                        break;
                    }
                    case "vibrate": cur.vibrate = !cur.vibrate; changed(); break;
                    case "snooze": {
                        int n = SNOOZES[0];
                        for (int i = 0; i < SNOOZES.length; i++) if (SNOOZES[i] == cur.snooze) n = SNOOZES[(i + 1) % SNOOZES.length];
                        cur.snooze = n;
                        changed();
                        break;
                    }
                    case "delete": sel[CONFIRM] = 0; show(CONFIRM); break;
                }
                break;
            case REPEAT: {
                int v = (Integer) t;
                if (v < 100) cur.days ^= 1 << v; else cur.days = v - 100;
                cur.set(cur.on, now);    // a one-off alarm needs its moment, a repeating one must drop it
                changed();
                rows.status(Alarm.daysText(cur.days));
                break;
            }
            case SOUND: {
                String[] s = sounds.get((Integer) t);
                cur.sound = s[0];
                cur.soundName = s[0].isEmpty() ? "" : s[1];
                stopPreview();
                st.schedule();
                show(EDIT);
                break;
            }
            case CONFIRM:
                if ("delete".equals(t)) {
                    st.delete(cur);
                    st.schedule();
                    show(LIST);
                    rows.status("Deleted");
                } else show(EDIT);
                break;
        }
    }

    /** Save the edited alarm and redraw the current list. */
    void changed() {
        st.sort();
        st.schedule();
        refresh();
    }

    void saveLabel() {
        if (mode != LABEL) return;
        cur.label = field.getText().toString().trim();
        st.schedule();
        show(EDIT);
    }

    // ---------- digit entry ----------

    void startEntry(int what) {
        entryFor = what;
        entry.digits = "";
        entry.duration = what == TIMER;
        entry.title = what == NEW ? "New alarm" : what == TIMER ? "Timer" : "Time for this alarm";
        entry.placeholder = what == TIME ? String.format(Locale.ROOT, "%02d%02d", cur.hour, cur.minute) : "";
        show(ENTRY);
        entry.invalidate();
    }

    boolean entryKey(int code) {
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) { entry.type(code - KeyEvent.KEYCODE_0); return true; }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (!entry.back()) leaveEntry();
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) { commitEntry(); return true; }
        return code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
            || code == KeyEvent.KEYCODE_STAR || code == KeyEvent.KEYCODE_POUND;
    }

    void leaveEntry() {
        if (entryFor == TIME) show(EDIT); else show(LIST);
    }

    void commitEntry() {
        long now = System.currentTimeMillis();
        if (entryFor == TIMER) {
            int secs = entry.secs();
            if (secs <= 0) return;
            ApiActivity.startTimer(this, secs, null);
            show(LIST);
            for (JSONObject p : st.pending) if ("timer".equals(p.optString("kind"))) select(p);
            return;
        }
        if (entryFor == TIME && entry.digits.isEmpty()) { show(EDIT); return; }  // nothing typed: keep
        if (!entry.complete()) return;
        int hh = entry.hour(), mm = entry.minute();
        if (entryFor == NEW) {
            Alarm a = st.add(hh, mm);
            st.schedule();
            show(LIST);
            select(a);
            rows.status("Rings in " + Alarm.until(a.next(now), now) + " · # to edit");
        } else {
            cur.hour = hh;
            cur.minute = mm;
            cur.set(true, now);      // a new time means: use it
            st.sort();
            st.schedule();
            show(EDIT);
            rows.status("Rings in " + Alarm.until(cur.next(now), now));
        }
    }

    /** Big digits with a live preview of when it will ring. */
    final class Entry extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        String title = "", digits = "", placeholder = "";
        boolean duration;

        Entry(Context c) {
            super(c);
            setDefaultFocusHighlightEnabled(false);
            p.setTypeface(Ui.FONT);
        }

        void type(int d) {
            if (duration) {
                if (digits.length() < 6 && !(digits.isEmpty() && d == 0)) digits += d;
            } else {
                int n = digits.length();
                if (n >= 4) return;
                if (n == 0 && d > 2) digits = "0";               // "7" means 07
                else if (n == 1 && digits.charAt(0) == '2' && d > 3) return;
                else if (n == 2 && d > 5) return;
                digits += d;
            }
            invalidate();
        }

        boolean back() {
            if (digits.isEmpty()) return false;
            digits = digits.substring(0, digits.length() - 1);
            if (digits.equals("0") && !duration) digits = "";
            invalidate();
            return true;
        }

        boolean complete() { return digits.length() == 4; }
        int hour() { return Integer.parseInt(digits.substring(0, 2)); }
        int minute() { return Integer.parseInt(digits.substring(2, 4)); }

        String six() { String s = "000000" + digits; return s.substring(s.length() - 6); }

        int secs() {
            String s = six();
            return Integer.parseInt(s.substring(0, 2)) * 3600 + Integer.parseInt(s.substring(2, 4)) * 60 + Integer.parseInt(s.substring(4, 6));
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Ui.BG);
            float w = getWidth();
            p.setTextSize(18 * k);
            p.setColor(Ui.DIM);
            c.drawText(Ui.fit(p, title, w - 2 * Ui.ROW_X), Ui.ROW_X, 30 * k, p);

            // the digits: typed ones white, the rest faint
            List<String> ch = new ArrayList<>();
            List<Integer> col = new ArrayList<>();
            if (duration) {
                String s = six();
                int typedFrom = 6 - digits.length();
                for (int i = 0; i < 6; i++) {
                    if (i == 2 || i == 4) { ch.add(":"); col.add(i > typedFrom ? Ui.FG : Ui.FAINT); }
                    ch.add(String.valueOf(s.charAt(i)));
                    col.add(i >= typedFrom ? Ui.FG : Ui.FAINT);
                }
            } else {
                for (int i = 0; i < 4; i++) {
                    if (i == 2) { ch.add(":"); col.add(digits.length() > 2 ? Ui.FG : Ui.FAINT); }
                    boolean typed = i < digits.length();
                    ch.add(typed ? String.valueOf(digits.charAt(i)) : placeholder.isEmpty() ? "–" : String.valueOf(placeholder.charAt(i)));
                    col.add(typed ? Ui.FG : Ui.FAINT);
                }
            }
            float size = (duration ? 56 : 80) * k;
            p.setTextSize(size);
            float total = 0;
            for (String s : ch) total += p.measureText(s);
            if (total > w - 16) { size *= (w - 16) / total; p.setTextSize(size); total = w - 16; }
            float x = (w - total) / 2, y = 120 * k;
            for (int i = 0; i < ch.size(); i++) {
                p.setColor(col.get(i));
                c.drawText(ch.get(i), x, y, p);
                x += p.measureText(ch.get(i));
            }

            // what it will do
            long now = System.currentTimeMillis();
            String line;
            if (duration) {
                int s = secs();
                line = s > 0 ? "Rings at " + RingService.clock(now + s * 1000L) : "Type h mm ss · 500 = 5 min";
            } else if (complete()) {
                Alarm a = new Alarm();
                a.hour = hour();
                a.minute = minute();
                line = "Rings in " + Alarm.until(a.nextAfter(now), now);
            } else line = digits.isEmpty() && !placeholder.isEmpty() ? "Punkt: keep · or type a new time" : "Type the time, e.g. 0645";
            p.setTextSize(20 * k);
            p.setColor(Ui.FG);
            line = Ui.fit(p, line, w - 12);
            c.drawText(line, (w - p.measureText(line)) / 2, 164 * k, p);

            String hint = duration ? "Punkt: start · Back: delete" : "Punkt: save · Back: delete";
            p.setTextSize(14 * k);
            p.setColor(Ui.DIM);
            c.drawText(hint, (w - p.measureText(hint)) / 2, getHeight() - 5 * k, p);
        }
    }

    // ---------- sounds ----------

    void loadSounds() {
        sounds = new ArrayList<>();
        sounds.add(new String[]{"", "Default"});
        try {
            RingtoneManager rm = new RingtoneManager(this);
            rm.setType(RingtoneManager.TYPE_ALARM);
            Cursor c = rm.getCursor();
            while (c != null && c.moveToNext())
                sounds.add(new String[]{rm.getRingtoneUri(c.getPosition()).toString(), c.getString(RingtoneManager.TITLE_COLUMN_INDEX)});
        } catch (Exception ignored) { }
    }

    String defaultTitle;
    String defaultTitle() {
        if (defaultTitle == null) {
            defaultTitle = "";
            try {
                Uri u = RingService.defaultSound(this);
                Ringtone r = u == null ? null : RingtoneManager.getRingtone(this, u);
                if (r != null) defaultTitle = r.getTitle(this);
            } catch (Exception ignored) { }
        }
        return defaultTitle;
    }

    final Runnable playPreview = () -> {
        stopPreview();
        if (mode != SOUND || rows.current() == null) return;
        try {
            String uri = sounds.get((Integer) rows.current().tag)[0];
            Uri u = uri.isEmpty() ? RingService.defaultSound(this) : Uri.parse(uri);
            if (u == null) return;
            preview = RingtoneManager.getRingtone(this, u);
            if (preview == null) return;
            preview.setAudioAttributes(RingService.ALARM);
            preview.play();
        } catch (Exception ignored) { }
    };

    /** In the sound list, play the focused sound once the selection has rested for a moment. */
    void previewSoon() {
        if (mode != SOUND) return;
        stopPreview();
        h.removeCallbacks(playPreview);
        h.postDelayed(playPreview, 500);
    }

    void stopPreview() {
        h.removeCallbacks(playPreview);
        try { if (preview != null) preview.stop(); } catch (Exception ignored) { }
        preview = null;
    }
}
