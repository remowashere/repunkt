package com.repunkt.phone;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.telecom.TelecomManager;
import android.text.format.DateUtils;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import com.repunkt.ui.Ui;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Phone: recent calls and the dialer, in the MP02 menu style.
 *
 * Recents (home): Up/Down move · Punkt or Call call back · # options (message, add contact, delete) ·
 *   digits or * start dialling · hold # start with # · Back closes.
 * Dialler: digits, * and # type · hold 0 for + · hold 1 (as first digit) for voicemail · Up/Down pick a
 *   contact suggestion (T9 name or number) · Call or Punkt dials · Back deletes, hold Back clears.
 *   Call with nothing typed fills in the last number called.
 */
public class MainActivity extends Activity {
    static final int RECENTS = 0, DIAL = 1, MENU = 2;
    static final String[] PERMS = {Manifest.permission.CALL_PHONE, Manifest.permission.READ_CALL_LOG,
        Manifest.permission.WRITE_CALL_LOG, Manifest.permission.READ_CONTACTS, Manifest.permission.READ_PHONE_STATE};

    final Handler h = new Handler();
    final ExecutorService io = Executors.newSingleThreadExecutor();
    Ui.Rows rows;
    DialView dial;
    int mode = RECENTS, recentSel;
    Contacts contacts = new Contacts();
    List<Recent> recents = new ArrayList<>();
    boolean loaded;
    String typed = "";
    List<Contacts.Entry> suggestions = new ArrayList<>();
    int sugSel = -1;              // -1 = the typed number itself
    final List<Runnable> actions = new ArrayList<>(); // one per menu row
    Runnable menuBack;            // what Back does in a menu

    /** One row of the call list: consecutive calls with the same number and type are grouped. */
    static final class Recent {
        final List<Long> ids = new ArrayList<>();
        String number, name;
        int type, duration;
        long date;
    }

    final ContentObserver logChanged = new ContentObserver(h) {
        @Override public void onChange(boolean self) { load(); }
    };

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        rows = new Ui.Rows(this);
        dial = new DialView(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(rows);
        root.addView(dial);
        setContentView(root);
        for (String p : PERMS) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) { requestPermissions(PERMS, 1); break; }
        show(RECENTS);
        handle(getIntent());
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) { load(); }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        handle(i);
    }

    /** DIAL/VIEW tel: pre-fill the dialler; CALL_BUTTON returns to a call in progress. */
    void handle(Intent i) {
        String a = i == null ? null : i.getAction();
        if (a == null) return;
        Uri u = i.getData();
        if ((Intent.ACTION_DIAL.equals(a) || Intent.ACTION_VIEW.equals(a)) && u != null && "tel".equals(u.getScheme())) {
            typed = u.getSchemeSpecificPart() == null ? "" : u.getSchemeSpecificPart();
            show(typed.isEmpty() ? RECENTS : DIAL);
        } else if (Intent.ACTION_CALL_BUTTON.equals(a)) {
            CallService s = CallService.I;
            if (s != null && !s.calls().isEmpty()) startActivity(new Intent(this, InCallActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            else show(RECENTS);
        } else if (Intent.ACTION_VIEW.equals(a) || Intent.ACTION_MAIN.equals(a)) {
            if (mode == MENU) show(RECENTS);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        try { getContentResolver().registerContentObserver(CallLog.Calls.CONTENT_URI, true, logChanged); }
        catch (Exception ignored) { }
        load();
        if (mode == RECENTS) MissedCalls.clear(this);
    }

    @Override protected void onPause() {
        super.onPause();
        getContentResolver().unregisterContentObserver(logChanged);
    }

    @Override protected void onDestroy() { io.shutdownNow(); super.onDestroy(); }

    /** Read contacts and the call log in the background, then redraw. */
    void load() {
        try {
            io.execute(() -> {
                Contacts c = Contacts.load(this);
                List<Recent> r = readLog(c);
                runOnUiThread(() -> {
                    contacts = c;
                    recents = r;
                    loaded = true;
                    if (mode == RECENTS) refresh();
                    if (mode == DIAL) suggest();
                });
            });
        } catch (Exception ignored) { } // after onDestroy
    }

    List<Recent> readLog(Contacts c) {
        List<Recent> r = new ArrayList<>();
        String[] cols = {CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE,
            CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.NUMBER_PRESENTATION};
        Uri u = CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter("limit", "300").build();
        try (Cursor k = getContentResolver().query(u, cols, null, null, CallLog.Calls.DATE + " DESC")) {
            Recent last = null;
            while (k != null && k.moveToNext()) {
                String number = k.getInt(6) == CallLog.Calls.PRESENTATION_ALLOWED ? k.getString(1) : "";
                if (number == null) number = "";
                int type = k.getInt(3);
                if (last != null && last.type == type && Contacts.digitsOf(last.number).equals(Contacts.digitsOf(number))) {
                    last.ids.add(k.getLong(0));
                    continue;
                }
                Recent e = new Recent();
                e.ids.add(k.getLong(0));
                e.number = number;
                e.type = type;
                e.date = k.getLong(4);
                e.duration = k.getInt(5);
                String name = c.name(number);
                e.name = name != null ? name : k.getString(2);
                r.add(e);
                last = e;
            }
        } catch (Exception ignored) { } // no READ_CALL_LOG yet
        return r;
    }

    // ---------- screens ----------

    void show(int m) {
        mode = m;
        rows.setVisibility(m == DIAL ? View.GONE : View.VISIBLE);
        dial.setVisibility(m == DIAL ? View.VISIBLE : View.GONE);
        (m == DIAL ? dial : rows).requestFocus();
        if (m == RECENTS) refresh();
        if (m == DIAL) suggest();
    }

    void refresh() {
        List<Ui.Item> it = new ArrayList<>();
        for (Recent e : recents) {
            String who = e.name != null && !e.name.isEmpty() ? e.name
                : e.number.isEmpty() ? getString(R.string.private_number) : Dial.pretty(this, e.number);
            if (e.ids.size() > 1) who += " (" + e.ids.size() + ")";
            StringBuilder sub = new StringBuilder(typeName(e.type));
            if (e.name != null && !e.name.isEmpty() && !e.number.isEmpty()) sub.append(" · ").append(Dial.pretty(this, e.number));
            if (e.duration > 0) sub.append(" · ").append(DateUtils.formatElapsedTime(e.duration));
            Ui.Item row = new Ui.Item(who, sub.toString(), e);
            row.right = mark(e.type) + when(e.date);
            it.add(row);
        }
        if (it.isEmpty()) it.add(new Ui.Item(getString(loaded ? R.string.no_calls : R.string.loading), getString(R.string.no_calls_sub), null));
        rows.hint = getString(R.string.hint_recents);
        rows.set(it, recentSel);
    }

    String typeName(int t) {
        switch (t) {
            case CallLog.Calls.INCOMING_TYPE: return getString(R.string.type_in);
            case CallLog.Calls.OUTGOING_TYPE: return getString(R.string.type_out);
            case CallLog.Calls.MISSED_TYPE: return getString(R.string.type_missed);
            case CallLog.Calls.VOICEMAIL_TYPE: return getString(R.string.type_voicemail);
            case CallLog.Calls.REJECTED_TYPE: return getString(R.string.type_rejected);
            case CallLog.Calls.BLOCKED_TYPE: return getString(R.string.type_blocked);
            default: return getString(R.string.type_other);
        }
    }

    /** Small direction mark before the time: ↙ in, ↗ out, × missed/rejected. */
    static String mark(int t) {
        switch (t) {
            case CallLog.Calls.OUTGOING_TYPE: return "\u2197 ";
            case CallLog.Calls.MISSED_TYPE: case CallLog.Calls.REJECTED_TYPE: case CallLog.Calls.BLOCKED_TYPE: return "\u00d7 ";
            default: return "\u2199 ";
        }
    }

    /** 14:02 today, "Yesterday", a weekday within the week, else 12 Dec. */
    String when(long t) {
        Calendar now = Calendar.getInstance(), c = Calendar.getInstance();
        c.setTimeInMillis(t);
        if (DateUtils.isToday(t)) return DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(t));
        if (DateUtils.isToday(t + DateUtils.DAY_IN_MILLIS)) return getString(R.string.yesterday);
        if (now.getTimeInMillis() - t < 6 * DateUtils.DAY_IN_MILLIS) return new SimpleDateFormat("EEE", Locale.getDefault()).format(new Date(t));
        return new SimpleDateFormat("d MMM", Locale.getDefault()).format(new Date(t));
    }

    Recent current() {
        Ui.Item i = rows.current();
        return i != null && i.tag instanceof Recent ? (Recent) i.tag : null;
    }

    /** A menu of (label, action) rows; Back runs back. */
    void menu(List<Ui.Item> items, List<Runnable> acts, Runnable back) {
        actions.clear();
        actions.addAll(acts);
        menuBack = back;
        mode = MENU;
        rows.hint = "";
        rows.set(items, 0);
        rows.setVisibility(View.VISIBLE);
        dial.setVisibility(View.GONE);
        rows.requestFocus();
    }

    void options(Recent e) {
        List<Ui.Item> it = new ArrayList<>();
        List<Runnable> a = new ArrayList<>();
        if (e != null && !e.number.isEmpty()) {
            it.add(new Ui.Item(getString(R.string.call), Dial.pretty(this, e.number), null)); a.add(() -> { show(RECENTS); call(e.number); });
            it.add(new Ui.Item(getString(R.string.send_message))); a.add(() -> { show(RECENTS); message(e.number); });
            if (e.name == null || e.name.isEmpty()) { it.add(new Ui.Item(getString(R.string.add_contact))); a.add(() -> { show(RECENTS); addContact(e.number); }); }
            it.add(new Ui.Item(getString(R.string.edit_before_call))); a.add(() -> { typed = e.number; show(DIAL); });
        }
        if (e != null) { it.add(new Ui.Item(getString(R.string.delete_entry))); a.add(() -> delete(e.ids, false)); }
        if (!recents.isEmpty()) { it.add(new Ui.Item(getString(R.string.clear_all))); a.add(this::confirmClearAll); }
        if (!Dial.isDefault(this)) { it.add(new Ui.Item(getString(R.string.make_default))); a.add(() -> { show(RECENTS); makeDefault(); }); }
        menu(it, a, () -> show(RECENTS));
    }

    void confirmClearAll() {
        List<Ui.Item> it = new ArrayList<>();
        List<Runnable> a = new ArrayList<>();
        it.add(new Ui.Item(getString(R.string.no))); a.add(() -> show(RECENTS));
        it.add(new Ui.Item(getString(R.string.yes_clear_all))); a.add(() -> delete(null, true));
        menu(it, a, () -> show(RECENTS));
        rows.status(getString(R.string.clear_all_q));
    }

    void info(String title, String text) {
        List<Ui.Item> it = new ArrayList<>();
        it.add(new Ui.Item(title, text, null));
        List<Runnable> a = new ArrayList<>();
        a.add(() -> show(RECENTS));
        menu(it, a, () -> show(RECENTS));
    }

    // ---------- actions ----------

    void call(String number) {
        if (Dial.local(this, number) != null) { info(number, Dial.local(this, number)); typed = ""; return; }
        String err = Dial.call(this, number);
        if (err != null) { say(err); return; }
        typed = "";
        show(RECENTS);
    }

    void voicemail() {
        String err = Dial.voicemail(this);
        typed = "";
        show(RECENTS);
        if (err != null) say(err);
    }

    /** A message on the bottom line of whichever screen is showing. */
    void say(String s) {
        rows.status(s);
        dialMsg = s; dialMsgAt = android.os.SystemClock.uptimeMillis();
        dial.invalidate();
        h.postDelayed(dial::invalidate, 4100);
    }

    void message(String number) {
        try { startActivity(new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)))); }
        catch (Exception e) { rows.status(getString(R.string.no_app)); }
    }

    void addContact(String number) {
        Intent i = new Intent(Intent.ACTION_INSERT).setType(ContactsContract.RawContacts.CONTENT_TYPE)
            .putExtra(ContactsContract.Intents.Insert.PHONE, number);
        try { startActivity(i); } catch (Exception e) { rows.status(getString(R.string.no_app)); }
    }

    void makeDefault() {
        try {
            startActivity(new Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, getPackageName()));
        } catch (Exception e) { rows.status(getString(R.string.no_app)); }
    }

    /** Delete some call-log rows (ids) or all of them. */
    void delete(List<Long> ids, boolean all) {
        StringBuilder where = new StringBuilder();
        if (!all) {
            where.append(CallLog.Calls._ID).append(" IN (");
            for (int i = 0; i < ids.size(); i++) where.append(i > 0 ? "," : "").append(ids.get(i));
            where.append(")");
        }
        final String w = all ? null : where.toString();
        io.execute(() -> {
            boolean ok;
            try { getContentResolver().delete(CallLog.Calls.CONTENT_URI, w, null); ok = true; } catch (Exception e) { ok = false; }
            final boolean done = ok;
            runOnUiThread(() -> { show(RECENTS); rows.status(getString(done ? R.string.deleted : R.string.need_call_log)); load(); });
        });
    }

    // ---------- dialler ----------

    void type(char c) {
        if (mode != DIAL) { typed = ""; show(DIAL); }
        typed += c;
        suggest();
    }

    void suggest() {
        suggestions = typed.isEmpty() || Dial.isCode(typed) ? new ArrayList<>() : contacts.search(typed, 20);
        sugSel = -1;
        dial.invalidate();
    }

    /** Call key / Punkt in the dialler. */
    void dialNow() {
        if (sugSel >= 0 && sugSel < suggestions.size()) { call(suggestions.get(sugSel).number); return; }
        if (typed.isEmpty()) { // fill in the last number called, as phones traditionally do
            for (Recent e : recents) if (e.type == CallLog.Calls.OUTGOING_TYPE && !e.number.isEmpty()) { typed = e.number; suggest(); return; }
            return;
        }
        call(typed);
    }

    // ---------- keys ----------

    boolean longPressed;
    boolean eatBackUp;   // Back went down in the dialler: its key-up must not close the app
    String dialMsg = ""; long dialMsgAt;

    static char keyChar(int c) {
        if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) return (char) ('0' + c - KeyEvent.KEYCODE_0);
        if (c == KeyEvent.KEYCODE_STAR) return '*';
        if (c == KeyEvent.KEYCODE_POUND) return '#';
        return 0;
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        if (e.getRepeatCount() == 0) longPressed = false;
        char ch = keyChar(c);
        switch (mode) {
            case MENU:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: rows.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: rows.move(1); return true;
                    case KeyEvent.KEYCODE_BACK: if (menuBack != null) menuBack.run(); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                        int i = rows.selected();
                        if (i >= 0 && i < actions.size()) actions.get(i).run();
                        return true;
                    }
                }
                return true;
            case RECENTS:
                if (c == KeyEvent.KEYCODE_POUND) { e.startTracking(); return true; } // short: options, hold: type #
                if (ch != 0) {
                    if (e.getRepeatCount() > 0) return true;
                    type(ch);
                    if (c == KeyEvent.KEYCODE_0 || c == KeyEvent.KEYCODE_1) e.startTracking();
                    return true;
                }
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: rows.move(-1); recentSel = rows.selected(); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: rows.move(1); recentSel = rows.selected(); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_CALL: {
                        Recent r = current();
                        if (r != null && !r.number.isEmpty()) call(r.number);
                        else if (c == KeyEvent.KEYCODE_CALL) { typed = ""; show(DIAL); dialNow(); }
                        return true;
                    }
                }
                break;
            case DIAL:
                if (ch != 0) {
                    if (e.getRepeatCount() > 0) return true;
                    type(ch);
                    if (c == KeyEvent.KEYCODE_0 || c == KeyEvent.KEYCODE_1) e.startTracking();
                    return true;
                }
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: if (sugSel >= 0) { sugSel--; dial.invalidate(); } return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: if (sugSel < suggestions.size() - 1) { sugSel++; dial.invalidate(); } return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_CALL: dialNow(); return true;
                    case KeyEvent.KEYCODE_BACK:
                        if (e.getRepeatCount() == 0) {
                            e.startTracking();
                            eatBackUp = true;
                            if (typed.isEmpty()) { show(RECENTS); return true; }
                            typed = typed.substring(0, typed.length() - 1);
                            if (typed.isEmpty()) show(RECENTS); else suggest();
                        }
                        return true;
                }
                break;
        }
        return super.onKeyDown(c, e);
    }

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        longPressed = true;
        if (c == KeyEvent.KEYCODE_0 && mode == DIAL && typed.endsWith("0")) {
            typed = typed.substring(0, typed.length() - 1) + "+";
            suggest();
            return true;
        }
        if (c == KeyEvent.KEYCODE_1 && mode == DIAL && typed.equals("1")) { voicemail(); return true; }
        if (c == KeyEvent.KEYCODE_POUND && mode == RECENTS) { type('#'); return true; }
        if (c == KeyEvent.KEYCODE_BACK && mode == DIAL) { typed = ""; show(RECENTS); return true; }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_POUND && mode == RECENTS && e.isTracking()) {
            if (!longPressed && !e.isCanceled()) options(current());
            return true;
        }
        if (c == KeyEvent.KEYCODE_BACK && eatBackUp) { eatBackUp = false; return true; }
        return super.onKeyUp(c, e);
    }

    // ---------- dialler view ----------

    /** Typed number large on top, contact suggestions below; the selected one is white with its number. */
    class DialView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k;

        DialView(Context c) {
            super(c);
            k = Ui.scale(c);
            p.setTypeface(Ui.FONT);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
        }

        @Override protected void onDraw(Canvas cv) {
            cv.drawColor(Ui.BG);
            float w = getWidth(), H = getHeight(), x = Ui.FOCUS_X;

            // the number: as large as fits, otherwise its end with ".." in front
            float size = Ui.FOCUS_T * k;
            p.setTextSize(size);
            while (p.measureText(typed) > w - 2 * x && size > Ui.ROW_T * k) { size -= 2; p.setTextSize(size); }
            String shown = typed;
            while (p.measureText(shown) > w - 2 * x && shown.length() > 1) shown = shown.substring(1);
            if (!shown.equals(typed)) shown = ".." + shown.substring(Math.min(2, shown.length()));
            p.setColor(sugSel < 0 ? Ui.FG : Ui.DIM);
            cv.drawText(shown, x, 48 * k, p);

            // who that number is, if it is a contact
            String who = contacts.name(typed);
            p.setTextSize(Ui.ROW_T * 0.75f * k); p.setColor(Ui.DIM);
            if (who != null) cv.drawText(Ui.fit(p, who, w - 2 * x), x + 2, 70 * k, p);

            p.setColor(Ui.FAINT);
            cv.drawRect(0, 78 * k, w, 78 * k + Math.max(1, k), p);

            // suggestions: keep the selected one in view
            float bottom = H - 22 * k, y = 80 * k;
            int first = Math.max(0, sugSel - 1);
            for (int i = first; i < suggestions.size() && y < bottom; i++) {
                Contacts.Entry e = suggestions.get(i);
                if (i == sugSel) {
                    p.setTextSize(Ui.ROW_T * k); p.setColor(Ui.FG);
                    cv.drawText(Ui.fit(p, e.name, w - 2 * x), x, y + 26 * k, p);
                    p.setTextSize(Ui.ROW_T * 0.75f * k); p.setColor(Ui.DIM);
                    String nr = Dial.pretty(getContext(), e.number) + (e.label.isEmpty() ? "" : " · " + e.label);
                    cv.drawText(Ui.fit(p, nr, w - 2 * x - 20), x + 20 * k, y + 46 * k, p);
                    y += 52 * k;
                } else {
                    p.setTextSize(Ui.ROW_T * 0.8f * k); p.setColor(Ui.DIM);
                    cv.drawText(Ui.fit(p, e.name, w - 2 * x - 20), x + 20 * k, y + 24 * k, p);
                    y += 28 * k;
                }
            }

            // bottom line: a status message, else the hint
            String b = android.os.SystemClock.uptimeMillis() - dialMsgAt < 4000 ? dialMsg : null;
            if (b == null || b.isEmpty()) b = getString(suggestions.isEmpty() ? R.string.hint_dial : R.string.hint_dial_pick);
            p.setTextSize(14 * k); p.setColor(Ui.DIM);
            float bw = p.measureText(b);
            cv.drawText(Ui.fit(p, b, w - 10), Math.max(5, (w - bw) / 2), H - 5 * k, p);
        }
    }
}
