package gh.remowashere.bold;

import android.app.Activity;
import android.app.AlarmManager;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.AlarmClock;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.telephony.PhoneStateListener;
import android.telephony.ServiceState;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.text.format.DateFormat;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import gh.remowashere.ui.Ui;
import java.text.Collator;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Basis of Bold: a copy of Rebirth's launcher (start/), extended with the app grid and extension points; Bold.java builds on it.
 * Home screen after the model of the Punkt launcher (com.android.launcher3 / SimLauncher), built the same way:
 *  Idle     large clock (77 px, x 5), weekday and date on the right (x 225), below from y 134 up to three
 *           rows at 24 px: notifications, network issue, battery (only when charging or low).
 *  Dot      main menu (Ui.Rows like LvListView), up = status menu (StatusMenu), down = notifications.
 *  Keys     digits, * and # dial, long-press 0 = "+", long-press 1 = voicemail, long-press 2-9 = speed dial (shortcut_N from Punkt's
 *           settings), Accept = call log, Back during a call = back to the call.
 * Better than the original: no accelerometer (the original ran continuously at ~100 Hz for
 * flip-to-silence), no permanent services; it draws only on the full minute (TIME_TICK)
 * and on real changes, and only while the screen is on. Own apps before Punkt's apps.
 */
public class Launcher extends Activity {
    static final int IDLE = 0, MENU = 1, STATUS = 2, NOTIFICATIONS = 3, EDIT = 4, MORE = 5, GRID = 6;
    static final String PHONE = "de.schlenstedt.mp02.telefon", MESSAGES = "de.schlenstedt.mp02.nachrichten",
        CONTACTS = "de.schlenstedt.mp02.kontakte", ALARM = "de.schlenstedt.mp02.wecker",
        NOTES = "de.schlenstedt.mp02.notizen", HELPER = "de.schlenstedt.mp02.helfer", SETTINGS = "com.android.settings";

    /** Menu: name and package(s); the first installed and enabled one wins (own app before Punkt's).
     *  The name shown comes from R.array.app_names (same order); the German name here is only a fallback. */
    static final String[][] APPS = {
        {"Phone", PHONE, "com.android.dialer"},
        {"Messages", MESSAGES, "com.android.mms"},
        {"Contacts", CONTACTS, "com.android.contacts"},
        {"Alarms", ALARM, "com.android.deskclock"},
        {"Notes", NOTES, "com.android.simnote"},
        {"Calendar", "de.schlenstedt.mp02.kalender", "ch.punkt.mp02.calendar"},
        {"Maps", "de.schlenstedt.mp02.karte"},
        {"Weather", "de.schlenstedt.mp02.wetter"},
        {"Listen", "de.schlenstedt.mp02.hoeren"},
        {"Lists", "de.schlenstedt.mp02.listen"},
        {"Dictation", "de.schlenstedt.mp02.diktat"},
        {"Focus", "de.schlenstedt.mp02.fokus"},
        {"Anki", "de.schlenstedt.mp02.karten"},
        {"Tickets", "de.schlenstedt.mp02.tickets"},
        {"Codes", "de.schlenstedt.mp02.codes"},
        {"Claude", "de.schlenstedt.mp02.frage"},
        {"Settings", HELPER, SETTINGS}
    };

    int view = IDLE;
    Clock clock; Header header; Ui.Rows list;
    SharedPreferences prefs;
    TelephonyManager tm;
    final Handler h = new Handler();
    int battery = -1, signal = -1, service = -1, menuSel;
    boolean charging, full, usb, off, longPress;
    int missedCalls, unreadSms;
    String message; long messageSince;

    // ---------- events (registered only while visible) ----------

    final BroadcastReceiver tick = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (a == null) return;
            switch (a) {
                case Intent.ACTION_SCREEN_OFF: off = true; if (view != IDLE) show(IDLE); return;
                case Intent.ACTION_SCREEN_ON: off = false; scan(); break;
                case Intent.ACTION_TIME_TICK: case Intent.ACTION_TIME_CHANGED: case Intent.ACTION_TIMEZONE_CHANGED:
                    redraw(); return;
                case Intent.ACTION_BATTERY_CHANGED: {
                    int l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
                    int p = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                    boolean v = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_FULL;
                    if (l == battery && (p != 0) == charging && v == full && (p == BatteryManager.BATTERY_PLUGGED_USB) == usb) return; // only voltage etc.
                    battery = l; charging = p != 0; full = v; usb = p == BatteryManager.BATTERY_PLUGGED_USB;
                    break;
                }
            }
            if (view == STATUS) status(false); else redraw();
        }
    };

    final Runnable rescan = new Runnable() {
        @Override public void run() { scan(); }
    };
    final ContentObserver observer = new ContentObserver(h) {
        @Override public void onChange(boolean self) { h.removeCallbacks(rescan); h.postDelayed(rescan, 800); }
    };
    final Runnable menuRefresh = () -> { if (view == MENU) { menuSel = list.selected(); buildMenu(); } else if (view == GRID) buildGrid(); };
    final Runnable statusRefresh = new Runnable() { @Override public void run() { if (view == STATUS) status(false); } };

    final PhoneStateListener radio = new PhoneStateListener() {
        @Override public void onServiceStateChanged(ServiceState s) {
            int d = s == null ? -1 : s.getState();
            if (d == service) return;
            service = d;
            if (view == STATUS) status(false); else redraw();
        }
        @Override public void onSignalStrengthsChanged(SignalStrength s) {
            int l = s == null ? -1 : s.getLevel();
            if (l == signal) return;
            signal = l;
            if (view == STATUS) status(false);
        }
    };

    /** Service state always (rarely), signal strength only in the status menu. */
    void radioListen(boolean on) {
        int what = !on ? PhoneStateListener.LISTEN_NONE
            : PhoneStateListener.LISTEN_SERVICE_STATE | (view == STATUS ? PhoneStateListener.LISTEN_SIGNAL_STRENGTHS : 0);
        try { tm.listen(radio, what); } catch (Exception ignored) { }
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        menu = new Menu(this);
        registerReceiver(counterReceiver, new IntentFilter(Counter.ACTION));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        Ui.window(this);
        prefs = getSharedPreferences("start", MODE_PRIVATE);
        tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        clock = new Clock(this);
        list = new Ui.Rows(this);
        header = new Header(this);
        grid = new Grid(this);
        root = new FrameLayout(this);
        root.addView(clock);
        root.addView(list);
        root.addView(header);
        root.addView(grid);
        setContentView(root);
        show(IDLE);
        // Without these permissions the counters (missed calls, new SMS) and speed dial would stay silently empty. Setup grants them;
        // if not, ask exactly once (not on every launch – the home screen must never hang in a prompt).
        if (!prefs.getBoolean("rechteGefragt", false)) {
            List<String> missing = new ArrayList<>();
            for (String r : new String[]{android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.READ_SMS,
                    android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.CALL_PHONE, android.Manifest.permission.READ_PHONE_STATE})
                if (checkSelfPermission(r) != PackageManager.PERMISSION_GRANTED) missing.add(r);
            prefs.edit().putBoolean("rechteGefragt", true).apply();
            if (!missing.isEmpty()) try { requestPermissions(missing.toArray(new String[0]), 1); asking = true; } catch (Exception ignored) { }
        }
        if (!asking) firstSetup(); // otherwise after the prompt (never two windows on top of each other)
    }

    boolean asking;

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) { scan(); firstSetup(); }

    /**
     * First-run setup on the phone (Helper app): show it exactly once by itself, as long as /sdcard/MP02/eingerichtet.txt is missing.
     * Setup writes the file at the end; later it stays reachable any time via its own entry in the menu.
     */
    void firstSetup() {
        if (prefs.getBoolean("einrichtungGezeigt", false)) return;
        prefs.edit().putBoolean("einrichtungGezeigt", true).apply();
        try {
            if (new java.io.File(new java.io.File(android.os.Environment.getExternalStorageDirectory(), "MP02"), "eingerichtet.txt").exists()) return;
        } catch (Exception ignored) { }
        try {
            startActivity(new Intent().setClassName("de.schlenstedt.mp02.helfer", "de.schlenstedt.mp02.helfer.Ersteinrichtung")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) { } // Helper missing: the home screen runs as usual
    }

    @Override protected void onDestroy() {
        try { unregisterReceiver(counterReceiver); } catch (Exception ignored) { }
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        IntentFilter f = new IntentFilter(Intent.ACTION_TIME_TICK);
        for (String a : new String[]{Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_BATTERY_CHANGED,
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF, Intent.ACTION_AIRPLANE_MODE_CHANGED,
                AudioManager.RINGER_MODE_CHANGED_ACTION, WifiManager.WIFI_STATE_CHANGED_ACTION,
                BluetoothAdapter.ACTION_STATE_CHANGED, "android.net.wifi.WIFI_AP_STATE_CHANGED"})
            f.addAction(a);
        registerReceiver(tick, f);
        try { getContentResolver().registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer); } catch (Exception ignored) { }
        try { getContentResolver().registerContentObserver(Uri.parse("content://sms"), true, observer); } catch (Exception ignored) { }
        off = !((PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
        service = -1;
        radioListen(true);
        scan();
        Counter.onChange = () -> h.post(menuRefresh);
        if (view == GRID) buildGrid(); else if (view == MENU) buildMenu(); else if (view == STATUS) status(false); else if (view == NOTIFICATIONS) notifications();
        clock.invalidate();
    }

    @Override protected void onPause() {
        super.onPause();
        unregisterReceiver(tick);
        getContentResolver().unregisterContentObserver(observer);
        radioListen(false);
        Counter.onChange = null;
        h.removeCallbacksAndMessages(null);
    }

    /** Home key: back to the clock, menu at the top again next time (like the original). */
    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); menuSel = 0; show(IDLE); }

    void show(int a) {
        if (a == MENU && inGrid()) a = GRID;
        view = a;
        clock.setVisibility(a == IDLE ? View.VISIBLE : View.GONE);
        list.setVisibility(a == IDLE || a == GRID ? View.GONE : View.VISIBLE);
        grid.setVisibility(a == GRID ? View.VISIBLE : View.GONE);
        if (a == GRID) { if (!gridKeep) { grid.focus = 0; grid.mode = Grid.TILES; } gridKeep = false; buildGrid(); grid.requestFocus(); }
        header.setVisibility(a == NOTIFICATIONS ? View.VISIBLE : View.GONE);
        list.hint = "";
        list.status("");
        if (a == MENU) buildMenu();
        else if (a == STATUS) status(true);
        else if (a == NOTIFICATIONS) notifications();
        if (!isFinishing()) radioListen(true);
        (a == IDLE ? clock : list).requestFocus();
    }

    void redraw() {
        if (off) return;
        if (view == IDLE) clock.invalidate(); else if (view == NOTIFICATIONS) header.invalidate();
    }

    /** Short feedback (like the original's toasts), on the idle screen as the top row. */
    void notice(String s) {
        if (view == IDLE) {
            message = s; messageSince = SystemClock.uptimeMillis();
            clock.invalidate();
            h.postDelayed(new Runnable() { @Override public void run() { clock.invalidate(); } }, 3100);
        } else list.status(s); // always visible, even without the key hint
    }

    // ---------- main menu ----------

    String pkg(String[] app) {
        PackageManager pm = getPackageManager();
        for (int i = 1; i < app.length; i++) {
            try { if (pm.getApplicationInfo(app[i], 0).enabled && pm.getLaunchIntentForPackage(app[i]) != null) return app[i]; }
            catch (PackageManager.NameNotFoundException ignored) { }
        }
        return null;
    }

    Menu menu;
    Grid grid;
    FrameLayout root;
    final Counter counterReceiver = new Counter();
    List<Menu.Entry> inMenu = new ArrayList<>();
    List<Menu.Entry> base = new ArrayList<>();
    Set<String> known = new HashSet<>();
    Menu.Entry edited; // the entry that Punkt long-press was pressed on (null = "More apps")

    /** Fixed list (own app before Punkt's) plus own Rebirth apps; order, favourites and hidden ones
     *  are configured on the phone (Punkt long-press). The remaining apps live under "More apps". */
    void buildMenu() {
        loadBase();
        inMenu = menu.entries(base, known);
        List<Ui.Item> it = new ArrayList<>();
        for (Menu.Entry e : inMenu) {
            Ui.Item x = new Ui.Item((e.digit > 0 ? e.digit + "  " : "") + e.name, null, e);
            int z = counter(e.pkg);
            if (z > 0) x.right = z > 99 ? "99+" : String.valueOf(z);
            it.add(x);
        }
        it.add(new Ui.Item(getString(R.string.more_apps), null, "more"));
        list.set(it, menuSel);
    }

    void loadBase() {
        List<Menu.Entry> base = new ArrayList<>();
        Set<String> known = new HashSet<>();
        known.add(getPackageName());
        String[] names = getResources().getStringArray(R.array.app_names);
        for (int j = 0; j < APPS.length; j++) {
            String[] a = APPS[j];
            for (int i = 1; i < a.length; i++) known.add(a[i]); // don't show replaced Punkt apps twice
            String p = pkg(a);
            if (p != null) base.add(new Menu.Entry(p, j < names.length ? names[j] : a[0], getPackageManager().getLaunchIntentForPackage(p)));
        }
        this.base = base; this.known = known;
    }

    String[] viewNames() {
        return new String[]{getString(R.string.layout_favourites), getString(R.string.layout_numbered),
            getString(R.string.layout_usage), getString(R.string.layout_drawer)};
    }

    // ---------- extension points (Bold.java overrides them) ----------

    /** Always the app grid instead of the list views. */
    boolean gridAlways() { return false; }
    boolean inGrid() { return gridAlways() || menu.view() == Menu.GRID; }
    /** Own idle screen; false = the one from Launcher. */
    boolean drawIdle(Canvas c, View v) { return false; }
    /** Extra rows in the status menu and their switching (true = handled). */
    void statusExtra(List<Ui.Item> it) { }
    boolean statusToggle(String k) { return false; }
    /** On the background thread of scan(): more data for the idle screen. */
    void scanExtra(Context c) { }

    // ---------- app grid (GRID view) ----------

    boolean gridKeep; // keep the focus on the next show(GRID)
    List<String> gridFav = new ArrayList<>();
    final List<Grid.Tile> gridAll = new ArrayList<>();

    void buildGrid() {
        loadBase();
        List<Menu.Entry> order = menu.order(base, known);
        inMenu = order;
        gridFav = menu.gridFav(order);
        java.util.Map<String, Menu.Entry> m = new java.util.HashMap<>();
        for (Menu.Entry e : order) m.put(e.pkg, e);
        List<Grid.Tile> l = new ArrayList<>();
        gridAll.clear();
        for (String p : menu.slots(order)) {
            Menu.Entry e = m.get(p);
            Grid.Tile k = e == null ? null : new Grid.Tile(e, e.name, counter(e.pkg), gridFav.contains(e.pkg));
            l.add(k);
            if (k != null) gridAll.add(k);
        }
        grid.title = getString(R.string.grid_title);
        grid.hiddenCount = menu.more(order).size();
        grid.texts = new String[]{getString(R.string.opt_title), getString(R.string.opt_fav_add), getString(R.string.opt_move),
            getString(R.string.opt_hide), getString(R.string.move_title), getString(R.string.move_place), getString(R.string.opt_fav_remove),
            getString(R.string.opt_info), getString(R.string.index_title), getString(R.string.grid_empty), getString(R.string.index_right),
            getString(R.string.index_apps), getString(R.string.index_hidden), getString(R.string.search_title), getString(R.string.search_hint),
            getString(R.string.search_none), getString(R.string.search_keys)};
        grid.set(l);
        if (grid.mode == Grid.SEARCH) grid.runSearch(gridAll);
    }

    /** Put the focus on app p (for reordering). */
    void gridFocusOn(String p) {
        for (int i = 0; i < grid.slots.size(); i++) { Grid.Tile k = grid.slots.get(i); if (k != null && k.e.pkg.equals(p)) { grid.focus = i; break; } }
        grid.invalidate();
    }

    /** Favourite on/off (* or option 1). */
    void gridFavorite(Grid.Tile k) {
        if (k == null) return;
        List<String> f = new ArrayList<>(gridFav);
        boolean was = f.remove(k.e.pkg);
        if (!was) f.add(k.e.pkg);
        menu.gridFavSet(f);
        buildGrid();
        gridFocusOn(k.e.pkg);
        grid.flash(getString(was ? R.string.grid_unfav : R.string.grid_fav, k.name));
    }

    /** Confirm a move: swap slots (never overwrite). */
    void gridDrop() {
        List<String> s = new ArrayList<>();
        for (Grid.Tile k : grid.slots) s.add(k == null ? "" : k.e.pkg);
        int from = grid.focus, to = grid.target;
        while (s.size() <= to) s.add("");
        String a = s.get(from);
        s.set(from, s.get(to));
        s.set(to, a);
        menu.slotsSet(s);
        grid.mode = Grid.TILES;
        buildGrid();
        gridFocusOn(a);
        Grid.Tile k = grid.current();
        if (k != null) grid.flash(getString(R.string.moved, k.name, Grid.two(grid.page() + 1), grid.focus % Grid.PER_PAGE + 1));
    }

    void gridHide(Grid.Tile k) {
        menu.hide(k.e.pkg);
        int old = grid.focus;
        grid.mode = Grid.TILES;
        buildGrid();
        int i = grid.occupied(Math.min(old, grid.slots.size() - 1), 1);
        if (i >= 0) grid.focus = i;
        grid.flash(getString(R.string.drawer_hidden, k.name));
    }

    void appInfo(Grid.Tile k) {
        open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", k.e.pkg, null)));
    }

    void gridOpen(Grid.Tile k) {
        if (k == null) return;
        openEntry(k.e);
    }

    /**
     * Keys of the app grid. One-shot actions (open, digits) fire on release and only without repeat,
     * so a held button doesn't start anything twice; only ▲/▼ repeat.
     */
    boolean gridKey(int c, KeyEvent e, int kind) { // kind: 0 = down, 1 = long-press, 2 = up
        boolean ok = dot(c);
        char z = digit(c);
        if (kind == 0) {
            if (e.getRepeatCount() == 0) longPress = false;
            switch (c) {
                case KeyEvent.KEYCODE_DPAD_UP: grid.move(-1); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN: grid.move(1); return true;
                case KeyEvent.KEYCODE_BACK:
                    if (e.getRepeatCount() > 0) return true;
                    switch (grid.mode) {
                        case Grid.SEARCH:
                            if (!grid.search.isEmpty()) { grid.search = grid.search.substring(0, grid.search.length() - 1); grid.runSearch(gridAll); return true; }
                            grid.mode = Grid.TILES; grid.invalidate(); return true;
                        case Grid.OPTIONS: case Grid.MOVE: case Grid.INDEX:
                            grid.mode = Grid.TILES; grid.invalidate(); return true;
                    }
                    show(IDLE); return true;
            }
            if (e.getRepeatCount() == 0) e.startTracking();
            return true;
        }
        if (kind == 1) { longPress = true; return true; }
        boolean brief = e.isTracking() && !e.isCanceled() && !longPress;
        if (!brief) return true;
        switch (grid.mode) {
            case Grid.OPTIONS: {
                int choice = ok ? grid.optFocus : z >= '1' && z <= '4' ? z - '1' : -1;
                Grid.Tile k = grid.current();
                if (choice < 0 || k == null) return true;
                if (choice == 0) { grid.mode = Grid.TILES; gridFavorite(k); }
                else if (choice == 1) { grid.mode = Grid.MOVE; grid.target = grid.focus; grid.invalidate(); }
                else if (choice == 2) gridHide(k);
                else { grid.mode = Grid.TILES; grid.invalidate(); appInfo(k); }
                return true;
            }
            case Grid.MOVE:
                if (ok) gridDrop();
                else if (z == '7') grid.flip(-1);
                else if (z == '9') grid.flip(1);
                else if (z >= '1' && z <= '6') { grid.target = grid.page() * Grid.PER_PAGE + (z - '1'); grid.invalidate(); }
                return true;
            case Grid.INDEX:
                if (z == '7') grid.flip(-1);
                else if (z == '9') grid.flip(1);
                else if (ok || (z >= '1' && z <= '6')) {
                    int i = ok ? grid.indexFocus : (grid.indexFocus / 4) * 4 + (z - '1');
                    if (z >= '5') return true; // four tiles per index page
                    if (i < grid.pages()) { grid.mode = Grid.TILES; grid.focus = Math.max(0, grid.occupied(i * Grid.PER_PAGE, 1)); grid.invalidate(); }
                    else if (i == grid.pages()) { grid.mode = Grid.TILES; menuSel = 0; view = MORE; grid.setVisibility(View.GONE); list.setVisibility(View.VISIBLE); moreApps(); }
                }
                return true;
            case Grid.SEARCH:
                if (ok) { Grid.Tile k = grid.currentMatch(); if (k != null) { grid.mode = Grid.TILES; gridOpen(k); } }
                else if (z >= '2' && z <= '9') { grid.search += z; grid.runSearch(gridAll); }
                return true;
        }
        if (ok) gridOpen(grid.current());
        else if (z >= '1' && z <= '6') { Grid.Tile k = grid.tile(z - '1'); if (k != null) gridOpen(k); }
        else if (z == '7') grid.flip(-1);
        else if (z == '9') grid.flip(1);
        else if (z == '8') { grid.mode = Grid.SEARCH; grid.search = ""; grid.runSearch(gridAll); }
        else if (z == '0') { grid.mode = Grid.INDEX; grid.indexFocus = grid.page(); grid.invalidate(); }
        else if (c == KeyEvent.KEYCODE_STAR) gridFavorite(grid.current());
        else if (c == KeyEvent.KEYCODE_POUND && grid.current() != null) { grid.mode = Grid.OPTIONS; grid.optFocus = 0; grid.invalidate(); }
        return true;
    }

    /** Counter for the menu: Phone = missed calls, Messages = unread SMS, otherwise open notifications. */
    int counter(String p) {
        if (p.equals(PHONE) || p.equals("com.android.dialer")) return missedCalls;
        if (p.equals(MESSAGES) || p.equals("com.android.mms")) return unreadSms;
        return Counter.count(this, p);
    }

    void openEntry(Menu.Entry e) {
        menu.opened(e.pkg);
        open(e.intent);
    }

    /** Punkt long-press on a menu entry: what you can do with it. */
    void edit(Menu.Entry e) {
        edited = e;
        view = EDIT;
        int a = menu.view();
        List<Ui.Item> it = new ArrayList<>();
        if (e != null) {
            if (a == Menu.FAVOURITES) for (int i = 1; i <= 3; i++)
                it.add(new Ui.Item(getString(R.string.as_favourite, i), null, "fav" + i));
            if (a != Menu.USAGE) {
                it.add(new Ui.Item(getString(R.string.move_up), null, "up"));
                it.add(new Ui.Item(getString(R.string.move_down), null, "down"));
            }
            it.add(new Ui.Item(getString(R.string.hide), null, "remove"));
        }
        String[] n = viewNames();
        it.add(new Ui.Item(getString(R.string.layout, n[a]), getString(R.string.layout_next, n[(a + 1) % Menu.VIEWS]), "ansicht"));
        list.hint = "";
        list.set(it, 0);
    }

    void editChoice(String t) {
        Menu.Entry e = edited;
        String p = e == null ? null : e.pkg;
        switch (t) {
            case "fav1": case "fav2": case "fav3": {
                String[] now = {"", "", ""};
                for (Menu.Entry x : inMenu) if (x.digit >= 1 && x.digit <= 3) now[x.digit - 1] = x.pkg;
                menu.favourite(t.charAt(3) - '1', p, now);
                break;
            }
            case "up": case "down": {
                menu.shift(order(), p, t.equals("up") ? -1 : 1);
                break;
            }
            case "remove": menu.hide(p); noticeAfter = getString(R.string.hidden); break;
            case "ansicht":
                menu.view((menu.view() + 1) % Menu.VIEWS); menuSel = 0;
                if (menu.view() == Menu.GRID) { show(GRID); grid.flash(getString(R.string.layout, viewNames()[Menu.GRID])); return; }
                if (view == EDIT && grid.getVisibility() == View.GONE) { show(MENU); return; }
                break;
        }
        view = MENU;
        buildMenu();
        if (p != null && !t.equals("remove") && !t.equals("ansicht"))
            for (int i = 0; i < inMenu.size(); i++) if (inMenu.get(i).pkg.equals(p)) { menuSel = i; list.set(list.items(), i); }
        if (noticeAfter != null) { list.status(noticeAfter); noticeAfter = null; }
    }
    String noticeAfter;

    /** The own order as it currently applies (independent of the view). */
    List<Menu.Entry> order() { return menu.order(base, known); }

    void moreApps() {
        view = MORE;
        List<Ui.Item> it = new ArrayList<>();
        for (Menu.Entry e : menu.more(inMenu)) it.add(new Ui.Item(e.name, null, e));
        if (!gridAlways()) {
            int a = menu.view();
            String[] n = viewNames();
            it.add(new Ui.Item(getString(R.string.layout, n[a]), getString(R.string.layout_next, n[(a + 1) % Menu.VIEWS]), "ansicht"));
        }
        list.hint = getString(R.string.more_apps_hint);
        list.set(it, 0);
    }

    /** Take an entry from "More apps" into the menu (shows hidden ones again). Via # or long-press Dot. */
    void moreAdd(Ui.Item it) {
        if (it == null || !(it.tag instanceof Menu.Entry)) return;
        Menu.Entry added = (Menu.Entry) it.tag;
        menu.add(added.pkg);
        if (inGrid()) { show(GRID); grid.flash(getString(R.string.added, added.name)); return; }
        view = MENU; buildMenu();
        list.status(getString(R.string.added, added.name));
    }

    // ---------- status menu (the original's StatusMenu) ----------

    /** Order like the original: [USB] [Tethering] network, battery, silent, airplane mode, Bluetooth; new: Wi-Fi, Helper. */
    void status(boolean first) {
        final String ON = getString(R.string.turn_on), AUS = getString(R.string.turn_off);
        List<Ui.Item> it = new ArrayList<>();
        if (usb) it.add(new Ui.Item(getString(R.string.usb_connection), getString(usbSync() ? R.string.sync_mode : R.string.charge_only), "usb"));
        if (tetheringAllowed()) {
            boolean t = hotspot();
            it.add(new Ui.Item(getString(t ? R.string.tethering_on : R.string.tethering_off), t ? AUS : ON, "tether"));
        }
        it.add(new Ui.Item(getString(R.string.network_percent, airplaneMode() ? 0 : Math.max(0, signal) * 25), netTip(), "net"));
        int a = battery >= 0 ? battery : ((BatteryManager) getSystemService(BATTERY_SERVICE)).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        it.add(new Ui.Item(getString(R.string.battery_is, a), getString(full ? R.string.full : charging ? R.string.charging : R.string.not_charging), "battery"));
        boolean silent = ((AudioManager) getSystemService(AUDIO_SERVICE)).getRingerMode() != AudioManager.RINGER_MODE_NORMAL;
        it.add(new Ui.Item(getString(silent ? R.string.silent_on : R.string.silent_off), silent ? AUS : ON, "silent"));
        boolean airplane = airplaneMode();
        it.add(new Ui.Item(getString(airplane ? R.string.airplane_on : R.string.airplane_off), airplane ? AUS : ON, "airplane"));
        BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
        if (bt != null) {
            boolean b = bt.isEnabled();
            it.add(new Ui.Item(getString(b ? R.string.bluetooth_on : R.string.bluetooth_off), b ? AUS : ON, "bt"));
        }
        WifiManager wm = wifi();
        if (wm != null) {
            boolean w = wm.isWifiEnabled();
            it.add(new Ui.Item(getString(w ? R.string.wifi_on : R.string.wifi_off), w ? AUS : ON, "wifi"));
        }
        statusExtra(it);
        if (start(HELPER) != null) it.add(new Ui.Item(getString(R.string.helper), null, "helper"));
        Ui.Item now = list.current();
        Object before = first || now == null ? "battery" : now.tag; // original: focus starts on the battery
        int sel = 0;
        for (int i = 0; i < it.size(); i++) if (it.get(i).tag.equals(before)) sel = i;
        list.set(it, sel);
    }

    void toggle(String k) {
        if (statusToggle(k)) { status(false); return; }
        String m = null;
        try {
            switch (k) {
                case "silent": m = silent(); break;
                case "airplane": airplaneToggle(); break;
                case "bt": {
                    BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
                    if (bt == null) break;
                    boolean on = bt.isEnabled();
                    if (on ? bt.disable() : bt.enable()) m = getString(on ? R.string.bluetooth_off : R.string.bluetooth_on);
                    else settings(k);
                    break;
                }
                case "wifi": {
                    WifiManager wm = wifi();
                    boolean on = wm.isWifiEnabled();
                    if (wm.setWifiEnabled(!on)) m = getString(on ? R.string.wifi_off : R.string.wifi_on);
                    else settings(k);
                    break;
                }
                case "tether": {
                    boolean on = hotspot();
                    if (hotspotSet(!on)) m = getString(on ? R.string.tethering_off : R.string.tethering_on);
                    else settings(k); // needs system permissions: then Punkt's tethering settings
                    break;
                }
                case "battery": return;
                default: settings(k); return; // net, usb, helper
            }
        } catch (Exception e) { settings(k); return; }
        if (view == IDLE) { if (m != null) notice(m); }
        else { status(false); h.postDelayed(statusRefresh, 700); } // Wi-Fi/Bluetooth need a moment
    }

    /** Long Dot key in the status menu (original: Bluetooth, tethering) or a fallback when switching isn't allowed. */
    boolean settings(String k) {
        switch (k) {
            case "net": return open(comp("com.android.phone", "com.android.phone.MobileNetworkSettings"), new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            case "battery": return open(new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
            case "silent": return open(new Intent(Settings.ACTION_SOUND_SETTINGS));
            case "airplane": return open(new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS), new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            case "bt": return open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            case "wifi": return open(new Intent(Settings.ACTION_WIFI_SETTINGS));
            case "tether": return open(comp(SETTINGS, "com.android.settings.Settings$TetheringSettingsActivity"),
                comp(SETTINGS, "com.android.settings.TetherSettings"), new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            case "usb": return open(comp(SETTINGS, "com.android.settings.OptionUsbDiffActivity").putExtra("other", usbSync() ? "Sync mode" : "Charging"));
            case "helper": return open(start(HELPER));
        }
        return false;
    }

    /** Like the original: on -> off; off -> vibrate or silent depending on "Vibrate when ringing". */
    String silent() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) {
            am.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
            return getString(R.string.silent_off);
        }
        boolean vib = Settings.System.getInt(getContentResolver(), "vibrate_when_ringing", 0) == 1;
        try { am.setRingerMode(vib ? AudioManager.RINGER_MODE_VIBRATE : AudioManager.RINGER_MODE_SILENT); }
        catch (SecurityException e) { am.setRingerMode(AudioManager.RINGER_MODE_VIBRATE); } // without do-not-disturb access
        return getString(R.string.silent_on);
    }

    boolean airplaneMode() { return Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) == 1; }

    /** Hidden interface (only with system permissions); otherwise the settings page. */
    void airplaneToggle() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            ConnectivityManager.class.getMethod("setAirplaneMode", boolean.class).invoke(cm, !airplaneMode());
        } catch (Throwable t) { settings("airplane"); }
    }

    WifiManager wifi() { return (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE); }

    boolean hotspot() {
        try { return (Boolean) WifiManager.class.getMethod("isWifiApEnabled").invoke(wifi()); }
        catch (Throwable t) { return false; }
    }

    boolean hotspotSet(boolean on) {
        try {
            Object r = WifiManager.class.getMethod("setWifiApEnabled", WifiConfiguration.class, boolean.class).invoke(wifi(), null, on);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) { return false; }
    }

    /** Punkt hides tethering via a system setting (persist.vendor.oem.function.tethering). */
    boolean tetheringAllowed() {
        String v = sysProp("persist.vendor.oem.function.tethering");
        return v == null || v.isEmpty() || v.equals("enabled");
    }

    static String sysProp(String k) {
        try { return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, k); }
        catch (Throwable t) { return null; }
    }

    boolean usbSync() { return Settings.System.getInt(getContentResolver(), "plugged_int_usb", 0) != 0; }

    String netTip() {
        String op = null;
        try { op = tm.getNetworkOperatorName(); } catch (Exception ignored) { }
        if (airplaneMode() || op == null || op.isEmpty()) return getString(R.string.not_available);
        String t = netType();
        return t == null || t.equals(op) ? op : op + " " + t;
    }

    String netType() {
        try {
            NetworkInfo ni = ((ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).getActiveNetworkInfo();
            if (ni == null || !ni.isConnected()) return null;
            if (ni.getType() == ConnectivityManager.TYPE_WIFI) return "Wi-Fi";
            if (ni.getType() != ConnectivityManager.TYPE_MOBILE) return null;
            switch (ni.getSubtype()) {
                case TelephonyManager.NETWORK_TYPE_GPRS: case TelephonyManager.NETWORK_TYPE_EDGE: case TelephonyManager.NETWORK_TYPE_CDMA:
                case TelephonyManager.NETWORK_TYPE_1xRTT: case TelephonyManager.NETWORK_TYPE_IDEN: return "2G";
                case TelephonyManager.NETWORK_TYPE_LTE: return "4G";
                case TelephonyManager.NETWORK_TYPE_UNKNOWN: return null;
                default: return "3G";
            }
        } catch (Exception e) { return null; }
    }

    // ---------- notifications (the original's NotificationList) ----------

    List<Ui.Item> entries() {
        List<Ui.Item> it = new ArrayList<>();
        if (missedCalls > 0) it.add(new Ui.Item(callsText(), null, "calls"));
        if (unreadSms > 0) it.add(new Ui.Item(smsText(), null, "sms"));
        AlarmManager.AlarmClockInfo w = null;
        try { w = ((AlarmManager) getSystemService(ALARM_SERVICE)).getNextAlarmClock(); } catch (Exception ignored) { }
        if (w != null) {
            Date d = new Date(w.getTriggerTime());
            String z = DateFormat.is24HourFormat(this) ? new SimpleDateFormat("HH:mm", Locale.getDefault()).format(d)
                : new SimpleDateFormat("h:mm a", Locale.getDefault()).format(d);
            it.add(new Ui.Item(getString(R.string.alarm_at, z), dayOf(w.getTriggerTime()), "alarm"));
        }
        return it;
    }

    String callsText() { return getResources().getQuantityString(R.plurals.missed_calls, missedCalls, missedCalls); }
    String smsText() { return getResources().getQuantityString(R.plurals.new_messages, unreadSms, unreadSms); }

    String dayOf(long t) {
        Calendar a = Calendar.getInstance(), b = Calendar.getInstance();
        b.setTimeInMillis(t);
        int d = b.get(Calendar.DAY_OF_YEAR) - a.get(Calendar.DAY_OF_YEAR) + 365 * (b.get(Calendar.YEAR) - a.get(Calendar.YEAR));
        if (d == 0) return getString(R.string.today);
        if (d == 1) return getString(R.string.tomorrow);
        return new SimpleDateFormat(getString(R.string.long_date_pattern), Locale.getDefault()).format(new Date(t));
    }

    void notifications() {
        List<Ui.Item> it = entries();
        if (it.isEmpty()) { if (view == NOTIFICATIONS) show(IDLE); return; }
        list.set(it, view == NOTIFICATIONS && list.size() == it.size() ? list.selected() : 0);
        header.invalidate();
    }

    void openNotification(String k) {
        switch (k) {
            case "calls": callLog(); break;
            case "sms": open(start(MESSAGES), comp("com.android.mms", "com.android.mms.ui.ConversationListMain"), start("com.android.mms")); break;
            case "alarm": open(start(ALARM), comp("com.android.deskclock", "com.android.deskclock.AlarmMain"), new Intent(AlarmClock.ACTION_SHOW_ALARMS)); break;
        }
    }

    /**
     * Only when coming back, when turning on and when the call log / SMS change; no permanent service.
     * Counts in the background (two queries against other processes), so the return to the clock doesn't stutter.
     */
    void scan() {
        final Context c = getApplicationContext();
        new Thread(() -> {
            final int a = count(c, CallLog.Calls.CONTENT_URI, CallLog.Calls.TYPE + "=" + CallLog.Calls.MISSED_TYPE + " AND " + CallLog.Calls.NEW + "=1");
            final int n = count(c, Uri.parse("content://sms/inbox"), "read=0");
            scanExtra(c);
            runOnUiThread(() -> {
                if (a == missedCalls && n == unreadSms) return;
                missedCalls = a; unreadSms = n;
                if (view == NOTIFICATIONS) notifications();
                if (view == MENU) { menuSel = list.selected(); buildMenu(); } else if (view == GRID) buildGrid();
                redraw();
            });
        }).start();
    }

    static int count(Context ctx, Uri u, String where) {
        try (Cursor c = ctx.getContentResolver().query(u, new String[]{"_id"}, where, null, null)) { return c == null ? 0 : c.getCount(); }
        catch (Exception e) { return 0; }
    }

    // ---------- launching, dialling ----------

    static Intent comp(String p, String c) { return new Intent(Intent.ACTION_MAIN).setClassName(p, c); }

    Intent start(String p) {
        try { return getPackageManager().getApplicationInfo(p, 0).enabled ? getPackageManager().getLaunchIntentForPackage(p) : null; }
        catch (Exception e) { return null; }
    }

    /** The same intent, but aimed at the own app if it accepts it; otherwise null. */
    Intent own(Intent i, String p) {
        Intent j = new Intent(i).setPackage(p);
        try { return getPackageManager().resolveActivity(j, 0) != null ? j : null; } catch (Exception e) { return null; }
    }

    /** The first intent that works; missing ones (null) are skipped. */
    boolean open(Intent... candidates) {
        for (Intent i : candidates) {
            if (i == null) continue;
            try { startActivity(new Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true; }
            catch (Exception ignored) { }
        }
        notice(getString(R.string.app_not_installed));
        return false;
    }

    void dial(String number) {
        Intent d = new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)).putExtra("fromActivity", "Launcher3");
        open(own(d, PHONE), d);
    }

    void call(Uri u) {
        Intent c = new Intent(Intent.ACTION_CALL, u);
        try { startActivity(new Intent(own(c, PHONE) != null ? own(c, PHONE) : c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception e) { if ("tel".equals(u.getScheme())) dial(u.getSchemeSpecificPart()); }
    }

    void callLog() {
        Intent v = new Intent(Intent.ACTION_VIEW).setType(CallLog.Calls.CONTENT_TYPE);
        open(own(v, PHONE), comp("com.android.dialer", "com.android.dialer.app.calllog.CallLogActivity"), v);
    }

    boolean inCall() {
        try { return tm.getCallState() != TelephonyManager.CALL_STATE_IDLE; } catch (Exception e) { return false; }
    }

    /** Back to the call: our phone app shows the call screen on CALL_BUTTON during a call. */
    void toCall() {
        Intent c = new Intent("android.intent.action.CALL_BUTTON");
        open(own(c, PHONE), c);
    }

    /** Like the original: broadcast to Punkt's settings; without a receiver, call the voicemail directly. */
    void mailbox() {
        Intent b = new Intent("launcher.intent.action.CALL_VOICEMAIL").setPackage(SETTINGS);
        try { if (!getPackageManager().queryBroadcastReceivers(b, 0).isEmpty()) { sendBroadcast(b); return; } }
        catch (Exception ignored) { }
        call(Uri.parse("voicemail:"));
    }

    void newMessage(String number) {
        Intent s = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + (number == null ? "" : Uri.encode(number))));
        open(own(s, MESSAGES), s);
    }

    void newContact() {
        Intent n = new Intent(Intent.ACTION_INSERT).setType(ContactsContract.RawContacts.CONTENT_TYPE);
        open(own(n, CONTACTS), n);
    }

    /**
     * Speed dial long-press 2-9: Punkt's setting shortcut_N ("type/..."): 0 call, 1 SMS, 2 new SMS, 3 new note,
     * 4 new contact, 5 voicemail, 6 app, 7 Bluetooth, 8 Wi-Fi, 9 tethering. Without an entry: speed dial of our own contacts app
     * (Settings.Global mp02_kurzN, the same as in the dialer).
     */
    void speedDial(int n) {
        if (n == 1) { mailbox(); return; }
        String s = null;
        try { s = Settings.System.getString(getContentResolver(), "shortcut_" + n); } catch (Exception ignored) { }
        if (s == null || s.isEmpty()) {
            // speed dial from our own contacts app (contact › number › "set speed dial" writes Settings.Global mp02_kurzN)
            String nr = null;
            try { nr = Settings.Global.getString(getContentResolver(), "mp02_kurz" + n); } catch (Exception ignored) { }
            if (nr == null || nr.isEmpty()) nr = prefs.getString("kurz" + n, "");
            if (nr.isEmpty()) dial(String.valueOf(n)); else call(Uri.fromParts("tel", nr, null));
            return;
        }
        switch (s.charAt(0)) {
            case '0': { String nr = contactNumber(s); if (nr.isEmpty()) dial(String.valueOf(n)); else call(Uri.fromParts("tel", nr, null)); break; }
            case '1': newMessage(contactNumber(s)); break;
            case '2': newMessage(null); break;
            case '3': open(new Intent("saveNote"), start(NOTES)); break;
            case '4': newContact(); break;
            case '5': mailbox(); break;
            case '6': { String[] t = s.split("/"); if (t.length >= 3) open(comp(t[1], t[2])); break; }
            case '7': toggle("bt"); break;
            case '8': toggle("wifi"); break;
            case '9': toggle("tether"); break;
            default: dial(String.valueOf(n));
        }
    }

    /** Like the original: the number after the last "/" is the raw_contact_id. */
    String contactNumber(String s) {
        try {
            long id = Long.parseLong(s.substring(s.lastIndexOf('/') + 1).trim());
            try (Cursor c = getContentResolver().query(ContactsContract.Data.CONTENT_URI,
                    new String[]{ContactsContract.CommonDataKinds.Phone.NUMBER},
                    ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?",
                    new String[]{String.valueOf(id), ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE}, null)) {
                if (c != null && c.moveToFirst()) return c.getString(0) == null ? "" : c.getString(0);
            }
        } catch (Exception ignored) { }
        return "";
    }

    // ---------- keys ----------

    static char digit(int c) {
        if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) return (char) ('0' + c - KeyEvent.KEYCODE_0);
        if (c == KeyEvent.KEYCODE_STAR) return '*';
        if (c == KeyEvent.KEYCODE_POUND) return '#';
        return 0;
    }

    static boolean dot(int c) { return c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER; }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_HOME) return true;
        if (view == GRID) return gridKey(c, e, 0);
        if (e.getRepeatCount() == 0) longPress = false;
        if (view != IDLE) return listKey(c, e);
        if (dot(c)) { if (e.getRepeatCount() == 0) show(MENU); return true; }
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: show(STATUS); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: if (!entries().isEmpty()) show(NOTIFICATIONS); return true;
            case KeyEvent.KEYCODE_CALL: case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_F1: case KeyEvent.KEYCODE_F3:
                if (e.getRepeatCount() == 0) e.startTracking();
                return true;
        }
        if (digit(c) != 0) { if (e.getRepeatCount() == 0) e.startTracking(); return true; } // short or long-press: onKeyUp/onKeyLongPress
        return super.onKeyDown(c, e);
    }

    boolean listKey(int c, KeyEvent e) {
        if (dot(c)) {
            if (e.getRepeatCount() > 0) return true;
            // Status: short = toggle, long-press = settings; menu and More apps: short = open, long-press = edit
            if (view == STATUS || view == MENU || view == MORE) { e.startTracking(); return true; }
            Ui.Item it = list.current();
            if (it == null) return true;
            if (view == EDIT) editChoice((String) it.tag);
            else openNotification((String) it.tag);
            return true;
        }
        // # = options/action on the entry (like in the grid), so it is the same everywhere:
        // More apps -> add into the menu, menu -> edit menu. (Long Dot still does the same.)
        if (c == KeyEvent.KEYCODE_POUND && (view == MENU || view == MORE)) {
            Ui.Item it = list.current();
            if (it != null && it.tag instanceof Menu.Entry) {
                if (view == MORE) moreAdd(it);
                else { menuSel = list.selected(); edit((Menu.Entry) it.tag); }
            }
            return true;
        }
        if (view == MENU) {
            char z = digit(c);
            if (z >= '1' && z <= '9') {
                for (int i = 0; i < inMenu.size(); i++)
                    if (inMenu.get(i).digit == z - '0') { menuSel = i; openEntry(inMenu.get(i)); return true; }
                list.nudgeHint();
                return true;
            }
        }
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (view == NOTIFICATIONS && list.selected() == 0) { show(IDLE); return true; } // like the original
                list.move(-1); moved(); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: list.move(1); moved(); return true;
            case KeyEvent.KEYCODE_BACK:
                if ((view == MORE || view == EDIT) && inGrid()) { gridKeep = true; show(GRID); return true; }
                if (view == EDIT || view == MORE) { view = MENU; buildMenu(); return true; }
                show(IDLE); return true;
        }
        return true;
    }

    void moved() {
        if (view == MENU) menuSel = list.selected();
        if (view == NOTIFICATIONS) header.invalidate();
    }

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        if (view == GRID) return gridKey(c, e, 1);
        if (view == STATUS && dot(c)) {
            longPress = true;
            Ui.Item it = list.current();
            if (it != null) settings((String) it.tag);
            return true;
        }
        if ((view == MENU || view == MORE) && dot(c)) {
            longPress = true;
            Ui.Item it = list.current();
            if (it == null) return true;
            if (view == MORE) {
                moreAdd(it);
            } else {
                menuSel = list.selected();
                edit(it.tag instanceof Menu.Entry ? (Menu.Entry) it.tag : null);
            }
            return true;
        }
        if (view != IDLE) return false;
        longPress = true;
        switch (c) {
            case KeyEvent.KEYCODE_POUND: notice(silent()); return true; // new: long-press # toggles silent (original: nothing)
            case KeyEvent.KEYCODE_STAR: case KeyEvent.KEYCODE_CALL: case KeyEvent.KEYCODE_BACK: return true;
            case KeyEvent.KEYCODE_F3: newContact(); return true;
            case KeyEvent.KEYCODE_F1: { // original: Pigeon (Signal); otherwise new SMS
                Intent p = start("org.thoughtcrime.securesms");
                if (p != null) open(p); else newMessage(null);
                return true;
            }
        }
        char z = digit(c);
        if (z == '0') { dial("+"); return true; }
        if (z >= '1' && z <= '9') { speedDial(z - '0'); return true; }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        if (view == GRID) return gridKey(c, e, 2);
        boolean brief = e.isTracking() && !e.isCanceled() && !longPress;
        if (view == STATUS && dot(c)) {
            Ui.Item it = list.current();
            if (brief && it != null) toggle((String) it.tag);
            return true;
        }
        if ((view == MENU || view == MORE) && dot(c)) {
            Ui.Item it = list.current();
            if (!brief || it == null) return true;
            if (it.tag instanceof Menu.Entry) {
                if (view == MENU) menuSel = list.selected();
                openEntry((Menu.Entry) it.tag);
            } else if ("more".equals(it.tag)) { menuSel = list.selected(); moreApps(); }
            else if ("ansicht".equals(it.tag)) {
                menu.view((menu.view() + 1) % Menu.VIEWS); menuSel = 0;
                String n = viewNames()[menu.view()];
                show(MENU);
                if (view == GRID) grid.flash(getString(R.string.layout, n)); else list.status(getString(R.string.layout, n));
            }
            return true;
        }
        if (view != IDLE || !brief) return super.onKeyUp(c, e);
        switch (c) {
            case KeyEvent.KEYCODE_CALL: if (inCall()) toCall(); else callLog(); return true;
            case KeyEvent.KEYCODE_BACK: if (inCall()) toCall(); return true;
            case KeyEvent.KEYCODE_F1: open(start(MESSAGES), comp("com.android.mms", "com.android.mms.ui.ConversationListMain")); return true;
            case KeyEvent.KEYCODE_F3: open(start(CONTACTS), comp("com.android.contacts", "com.android.contacts.activities.SimcomPeopleActivity"), start("com.android.contacts")); return true;
        }
        char z = digit(c);
        if (z != 0) { dial(String.valueOf(z)); return true; }
        return super.onKeyUp(c, e);
    }

    // ---------- idle screen (idle_screen.xml) ----------

    String weekday(Date d) {
        String w = new SimpleDateFormat("EEE", Locale.getDefault()).format(d);
        return w.endsWith(".") ? w.substring(0, w.length() - 1) : w;
    }

    String date(Date d) { return new SimpleDateFormat(getString(R.string.idle_date_pattern), Locale.getDefault()).format(d); }

    String time(Date d) { return new SimpleDateFormat(DateFormat.is24HourFormat(this) ? "H:mm" : "h:mm", Locale.getDefault()).format(d); }

    final class Clock extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k;

        Clock(Context c) { super(c); k = Ui.scale(c); setFocusable(true); setDefaultFocusHighlightEnabled(false); p.setTypeface(Ui.FONT); }

        @Override protected void onDraw(Canvas c) {
            if (drawIdle(c, this)) return;
            c.drawColor(Ui.BG);
            Date now = new Date();
            p.setColor(Ui.FG);
            p.setTextSize(77 * k);
            // clock not set yet (after the launcher without network it reads 1970/2018): dashes instead of 00:00
            boolean timeSet = now.getTime() > 1704067200000L;
            String t = timeSet ? time(now) : "--:--";
            c.drawText(t, 5 * k, 120 * k, p);
            float right = 5 * k + p.measureText(t);
            if (!DateFormat.is24HourFormat(getContext())) {
                p.setTextSize(16 * k);
                c.drawText(Calendar.getInstance().get(Calendar.AM_PM) == Calendar.AM ? "AM" : "PM", right + 2 * k, 120 * k, p);
                right += 2 * k + p.measureText("PM");
            }
            p.setTextSize(24 * k);
            float dx = Math.max(225 * k, right + 12 * k);
            if (timeSet) { c.drawText(weekday(now), dx, 87 * k, p); c.drawText(date(now), dx, 119 * k, p); }
            p.setTextSize(Ui.ROW_T * k); p.setColor(Ui.DIM);
            float y = 162 * k;
            for (String s : rows()) {
                if (y > getHeight() - 4 * k) break;
                c.drawText(Ui.fit(p, s, getWidth() - Ui.ROW_X - 4), Ui.ROW_X, y, p);
                y += Ui.ROW_H * k;
            }
        }

        /** Like the original: notifications, network issue, battery only when it is charging or low. */
        List<String> rows() {
            List<String> z = new ArrayList<>();
            if (message != null && SystemClock.uptimeMillis() - messageSince < 3000) z.add(message);
            if (missedCalls > 0 && unreadSms > 0) // new: with only one kind it is shown directly
                z.add(getString(R.string.n_notifications, missedCalls + unreadSms));
            else if (missedCalls > 0) z.add(callsText());
            else if (unreadSms > 0) z.add(smsText());
            String n = netNotice();
            if (n != null) z.add(n);
            if (full || (charging && battery == 100)) z.add(getString(R.string.fully_charged));
            else if (charging && battery >= 0) z.add(getString(R.string.charging_percent, battery));
            else if (battery >= 0 && battery <= 5) z.add(getString(R.string.very_low_battery, battery));
            else if (battery >= 0 && battery <= 10) z.add(getString(R.string.low_battery, battery));
            if (z.size() < 3 && ((AudioManager) getSystemService(AUDIO_SERVICE)).getRingerMode() != AudioManager.RINGER_MODE_NORMAL)
                z.add(getString(R.string.silent_on)); // new: there is no status bar
            return z;
        }
    }

    String netNotice() {
        if (airplaneMode()) return getString(R.string.airplane_mode);
        int sim;
        try { sim = tm.getSimState(); } catch (Exception e) { return null; }
        if (sim == TelephonyManager.SIM_STATE_ABSENT) return getString(R.string.no_sim);
        if (sim != TelephonyManager.SIM_STATE_READY) return null;
        int d = service;
        if (d < 0) try { ServiceState s = tm.getServiceState(); if (s != null) d = s.getState(); } catch (Exception ignored) { }
        if (d < 0 || d == ServiceState.STATE_IN_SERVICE) return null;
        return getString(d == ServiceState.STATE_OUT_OF_SERVICE ? R.string.no_service : R.string.no_signal);
    }

    /** Small clock above the notification list (in the original the header into which the big clock shrinks). */
    final class Header extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k;

        Header(Context c) { super(c); k = Ui.scale(c); p.setTypeface(Ui.FONT); }

        @Override protected void onDraw(Canvas c) {
            float y = (Ui.HEAD - (list.selected() + 1) * Ui.ROW_H + Ui.ROW_H * 0.72f) * k;
            if (y < 20 * k) return;
            Date d = new Date();
            p.setTextSize(Ui.ROW_T * k); p.setColor(Ui.DIM);
            c.drawText(Ui.fit(p, time(d) + "   " + weekday(d) + " " + date(d), getWidth() - Ui.ROW_X - 4), Ui.ROW_X, y, p);
        }
    }
}
