package com.repunkt.weather;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.text.format.DateUtils;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.net.UnknownHostException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Weather: today and the coming week, in the MP02 menu style.
 *
 * Forecast list: up/down move, * refresh now, # choose place, Back closes.
 * Place menu: "My location" or "Search place" (type a name, Punkt searches, Punkt picks a hit).
 *
 * Every successful fetch also writes MP02/weather.txt for the launcher (see Forecast).
 */
public class MainActivity extends Activity {
    static final int LIST = 0, PLACE = 1, SEARCH = 2, RESULTS = 3;
    static final long FRESH_MS = 10 * 60 * 1000L;   // younger data is not refetched on open
    static final long LOCATE_MS = 20000;
    static final int PERMS = 1;

    int screen = LIST;
    Ui.Rows rows;
    LinearLayout searchBox;
    Input input;
    final ExecutorService io = Executors.newSingleThreadExecutor();

    Forecast data;            // what is shown; null until loaded
    boolean fetching;
    String error;             // last fetch error, or null
    int fetchRun, searchRun;  // ignore answers of older requests
    List<Where.Hit> hits;     // null while searching
    String searchError;

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        float k = Ui.scale(this);
        rows = new Ui.Rows(this);
        rows.rightBelow = true; // min/max goes beside the description, so long day names fit

        // search screen: a small title and the text field, where the focused row would be
        TextView title = new TextView(this);
        title.setText(R.string.search_title);
        title.setTextColor(Ui.DIM);
        title.setTypeface(Ui.FONT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * k);
        input = new Input(this, getString(R.string.search_place));
        input.setHintTextColor(Ui.FAINT);
        input.setOnEditorActionListener((v, id, e) -> {
            if (id == EditorInfo.IME_ACTION_DONE || id == EditorInfo.IME_ACTION_SEARCH) { search(); return true; }
            return false;
        });
        searchBox = new LinearLayout(this);
        searchBox.setOrientation(LinearLayout.VERTICAL);
        searchBox.setPadding(Ui.ROW_X - 4, (int) (Ui.HEAD * k - 30 * k), 8, 0);
        searchBox.addView(title, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        searchBox.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout root = new FrameLayout(this);
        root.addView(rows);
        root.addView(searchBox);
        setContentView(root);

        RefreshJob.schedule(this);
        askPermissions();
        data = Forecast.cached(this);
        show(LIST);
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        data = data == null ? Forecast.cached(this) : newer(data, Forecast.cached(this));
        refresh();
        if (data == null || System.currentTimeMillis() - data.time > FRESH_MS) fetch();
        relocate();
    }

    @Override protected void onDestroy() { io.shutdownNow(); super.onDestroy(); }

    static Forecast newer(Forecast a, Forecast b) { return b != null && b.time > a.time ? b : a; }

    void askPermissions() {
        List<String> want = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                                     Manifest.permission.WRITE_EXTERNAL_STORAGE})
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) want.add(p);
        if (!want.isEmpty()) requestPermissions(want.toArray(new String[0]), PERMS);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        fetch();      // now with location and/or the shared file
        relocate();
    }

    // ---------- data ----------

    /** Fetch in the background; the list shows "Updating …" meanwhile. */
    void fetch() {
        final int run = ++fetchRun;
        fetching = true;
        error = null;
        refresh();
        try {
            io.execute(() -> {
                Forecast f = null;
                String err = null;
                try { f = Forecast.update(this); }
                catch (UnknownHostException | java.net.SocketTimeoutException | java.net.ConnectException e) { err = getString(R.string.no_connection); }
                catch (Exception e) { err = getString(R.string.failed); }
                final Forecast got = f;
                final String e = err;
                runOnUiThread(() -> {
                    if (run != fetchRun) return;
                    fetching = false;
                    error = e;
                    if (got != null) {
                        data = got;
                        if (!Forecast.sharedOk) rows.status(getString(R.string.no_storage));
                    }
                    refresh();
                });
            });
        } catch (Exception ignored) { } // after onDestroy
    }

    /** With "my location": if the stored fix is old, get a fresh one and refetch when it moved. */
    void relocate() {
        if (!Where.stale(this) || !Where.mayLocate(this)) return;
        final Where.Spot before = Where.spot(this);
        Where.locate(this, LOCATE_MS, got -> {
            if (!got || isDestroyed()) return;
            Where.Spot now = Where.spot(this);
            float[] d = new float[1];
            android.location.Location.distanceBetween(before.lat, before.lon, now.lat, now.lon, d);
            if (d[0] > 1000 || data == null) fetch();
        });
    }

    // ---------- screens ----------

    List<Ui.Item> items() {
        List<Ui.Item> r = new ArrayList<>();
        switch (screen) {
            case LIST: {
                if (data == null) {
                    r.add(new Ui.Item(getString(fetching ? R.string.updating : R.string.no_data),
                                      fetching ? null : error != null ? error : getString(R.string.no_data_sub), null));
                    break;
                }
                r.add(new Ui.Item(getString(R.string.now, data.nowTemp + "°"),
                                  Forecast.capital(Forecast.describe(data.nowCode)) + " · " + data.place, null));
                String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
                for (Forecast.Day d : data.days) {
                    if (d.date.compareTo(today) < 0) continue; // old cache: skip days gone by
                    String sub = Forecast.capital(Forecast.describe(d.code));
                    if (d.rain >= 0) sub += " · " + getString(R.string.rain, d.rain);
                    Ui.Item it = new Ui.Item(dayName(d.date, today), sub, d);
                    it.right = d.min + "° / " + d.max + "°";
                    r.add(it);
                }
                break;
            }
            case PLACE: {
                boolean fixed = Where.fixed(this);
                String here = data != null && !fixed ? getString(R.string.in_use, data.place) : getString(R.string.my_location_sub);
                if (!fixed && !Where.mayLocate(this)) here = getString(R.string.no_location_access);
                r.add(new Ui.Item(getString(R.string.my_location), here, "auto"));
                r.add(new Ui.Item(getString(R.string.search_place), fixed ? getString(R.string.in_use, Where.fixedName(this)) : null, "search"));
                break;
            }
            case RESULTS:
                if (hits == null) { r.add(new Ui.Item(getString(searchError != null ? R.string.failed : R.string.searching), searchError, null)); break; }
                for (Where.Hit h : hits) r.add(new Ui.Item(h.spot.name, h.region, h));
                if (r.isEmpty()) r.add(new Ui.Item(getString(R.string.no_results), getString(R.string.no_results_sub), null));
                break;
        }
        return r;
    }

    /** "Today", "Tomorrow", else the English weekday. */
    String dayName(String date, String today) {
        if (date.equals(today)) return getString(R.string.today);
        Calendar c = Calendar.getInstance();
        c.add(Calendar.DAY_OF_YEAR, 1);
        if (date.equals(new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.getTime()))) return getString(R.string.tomorrow);
        try {
            Date d = new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date);
            return new SimpleDateFormat("EEEE", Locale.ENGLISH).format(d);
        } catch (Exception e) {
            return date;
        }
    }

    /** Bottom line of the forecast list: progress, error, or when it was updated plus the keys. */
    String listHint() {
        if (fetching) return getString(R.string.updating);
        String when = null;
        if (data != null) {
            String pattern = DateUtils.isToday(data.time) ? "HH:mm" : "EEE HH:mm";
            when = new SimpleDateFormat(pattern, Locale.ENGLISH).format(new Date(data.time));
        }
        if (error != null) return when == null ? error : error + " · " + when;
        return when == null ? "" : getString(R.string.updated, when);
    }

    void refresh() {
        if (screen == SEARCH) return;
        rows.hint = screen == LIST ? listHint() : getString(R.string.hint_place);
        rows.set(items(), rows.selected());
    }

    void show(int s) {
        screen = s;
        boolean typing = s == SEARCH;
        rows.setVisibility(typing ? View.GONE : View.VISIBLE);
        searchBox.setVisibility(typing ? View.VISIBLE : View.GONE);
        // Outside the text field the keyboard must not stay attached to it, or the MP02 keyboard
        // takes * and # for itself before the app sees them.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        input.setFocusable(typing);
        input.setFocusableInTouchMode(typing);
        if (typing) {
            input.requestFocus();
            input.setSelection(input.getText().length());
            imm.restartInput(input);
            input.showKeyboard();
        } else {
            input.hideKeyboard();
            rows.requestFocus();
            imm.restartInput(rows);
            int select = 0;
            if (s == PLACE && Where.fixed(this)) select = 1;
            rows.hint = s == LIST ? listHint() : getString(R.string.hint_place);
            rows.set(items(), select);
        }
    }

    void search() {
        String q = input.getText().toString().trim();
        if (q.isEmpty()) return;
        final int run = ++searchRun;
        hits = null;
        searchError = null;
        show(RESULTS);
        try {
            io.execute(() -> {
                List<Where.Hit> got = null;
                String err = null;
                try { got = Where.search(q); } catch (Exception e) { err = getString(R.string.no_connection); }
                final List<Where.Hit> g = got;
                final String e = err;
                runOnUiThread(() -> {
                    if (run != searchRun || screen != RESULTS) return;
                    hits = g;
                    searchError = e;
                    rows.set(items(), 0);
                });
            });
        } catch (Exception ignored) { }
    }

    void choose() {
        Ui.Item it = rows.current();
        if (it == null || it.tag == null) return;
        Object t = it.tag;
        if (screen == PLACE) {
            if ("auto".equals(t)) {
                Where.setAuto(this);
                if (!Where.mayLocate(this)) askPermissions();
                show(LIST);
                fetch();
                relocate();
            } else if ("search".equals(t)) {
                show(SEARCH);
            }
        } else if (screen == RESULTS && t instanceof Where.Hit) {
            Where.setFixed(this, ((Where.Hit) t).spot);
            input.setText("");
            show(LIST);
            fetch();
        }
    }

    // ---------- keys ----------

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (screen == SEARCH && e.getAction() == KeyEvent.ACTION_DOWN) {
            int c = e.getKeyCode();
            if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { search(); return true; }
            // Back deletes while there is text (the keyboard's own behaviour); on an empty field it leaves
            if (c == KeyEvent.KEYCODE_BACK && input.getText().length() == 0) { show(PLACE); return true; }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (screen == SEARCH) return super.onKeyDown(code, e);
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: rows.move(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: rows.move(1); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: choose(); return true;
            case KeyEvent.KEYCODE_STAR: if (screen == LIST) fetch(); return true;
            case KeyEvent.KEYCODE_POUND: if (screen == LIST) show(PLACE); return true;
            case KeyEvent.KEYCODE_BACK:
                if (screen == LIST) return super.onKeyDown(code, e);
                if (screen == RESULTS) { show(SEARCH); return true; }
                show(LIST);
                return true;
        }
        return super.onKeyDown(code, e);
    }
}
