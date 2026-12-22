package com.repunkt.bold;

import android.app.Activity;
import android.app.AlarmManager;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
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
import com.repunkt.ui.Ui;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Launcher — the keypad home screen that Bold is built on.
 *
 * <p>It is an original implementation of a feature-phone launcher for the MP02: a full-screen
 * Activity that owns a handful of swappable screens and translates the twelve-key keypad into
 * actions. Nothing runs in the background — the Activity only listens while it is on screen, and
 * only repaints on the minute tick or on a real state change, so the idle screen costs as close
 * to nothing as the platform allows.
 *
 * <p>The screens are:
 * <ul>
 *   <li><b>Idle</b> — a large clock drawn by {@link Clock}, with a few status lines underneath.
 *       Bold replaces this wholesale through {@link #drawIdle}.</li>
 *   <li><b>Menu / More</b> — the app list, rendered with {@link Ui.Rows}.</li>
 *   <li><b>Grid</b> — the six-slot app grid ({@link Grid}); Bold always uses this.</li>
 *   <li><b>Status</b> — quick toggles reached with ▲.</li>
 *   <li><b>Notifications</b> — missed calls, unread SMS and the next alarm, reached with ▼.</li>
 *   <li><b>Edit</b> — per-app actions when a menu row is held.</li>
 * </ul>
 *
 * <p>Key map on the idle screen: digits and * # dial, Dot opens the menu, ▲ the status menu, ▼ the
 * notifications; hold 0 for "+", hold 1 for voicemail, hold 2–9 for speed dial, Accept shows the
 * call log (or returns to an ongoing call). Subclasses extend behaviour through the hooks near the
 * bottom of this file rather than by editing the core.
 */
public class Launcher extends Activity {

    // Screen identifiers for the single `screen` field.
    static final int IDLE = 0, MENU = 1, STATUS = 2, NOTIFICATIONS = 3, EDIT = 4, MORE = 5, GRID = 6;

    // Packages referenced by name in several places.
    static final String PHONE = "de.schlenstedt.mp02.telefon",
        MESSAGES = "de.schlenstedt.mp02.nachrichten",
        CONTACTS = "de.schlenstedt.mp02.kontakte",
        ALARM = "de.schlenstedt.mp02.wecker",
        NOTES = "de.schlenstedt.mp02.notizen",
        HELPER = "de.schlenstedt.mp02.helfer",
        SETTINGS = "com.android.settings";

    /**
     * The catalogue of apps the launcher knows about, in display order. Each row is
     * {@code { fallbackName, preferredPackage, alternativePackage... }}: the first installed and
     * enabled package wins, so an own app takes precedence over the stock/Punkt one it replaces.
     * The label actually shown comes from {@code R.array.app_names} at the same index; the name in
     * this table is only a fallback. {@link Menu} reads this table too.
     */
    static final String[][] APPS = {
        {"Phone", PHONE, "com.android.dialer"},
        {"Messages", MESSAGES, "com.android.mms"},
        {"Contacts", CONTACTS, "com.android.contacts"},
        {"Alarms", ALARM, "com.android.deskclock"},
        {"Notes", NOTES, "com.android.simnote"},
        {"Calendar", "de.schlenstedt.mp02.kalender", "ch.punkt.mp02.calendar"},
        {"Maps", "de.schlenstedt.mp02.karte"},
        {"Weather", "de.schlenstedt.mp02.wetter"},
        {"Music", "com.repunkt.music", "de.schlenstedt.mp02.hoeren"},
        {"Lists", "de.schlenstedt.mp02.listen"},
        {"Dictation", "de.schlenstedt.mp02.diktat"},
        {"Focus", "de.schlenstedt.mp02.fokus"},
        {"Anki", "de.schlenstedt.mp02.karten"},
        {"Tickets", "de.schlenstedt.mp02.tickets"},
        {"Codes", "de.schlenstedt.mp02.codes"},
        {"Claude", "de.schlenstedt.mp02.frage"},
        {"Settings", HELPER, SETTINGS}
    };

    // --- views and services ---
    FrameLayout root;
    Clock clock;
    Header header;
    Ui.Rows list;
    Grid grid;
    Menu menu;
    SharedPreferences prefs;
    TelephonyManager tm;
    final Handler h = new Handler();
    final Counter counterReceiver = new Counter();

    // --- current state ---
    int screen = IDLE;
    int menuSel;
    int battery = -1, signal = -1, service = -1;
    boolean charging, full, usb, screenOff, held, permissionPrompt;
    int missedCalls, unreadSms;
    String flash;          // transient idle-screen line
    long flashAt;
    String deferredStatus;  // a status line to show after the menu is rebuilt

    // Menu bookkeeping (shared with Grid building).
    List<Menu.Entry> inMenu = new ArrayList<>();
    List<Menu.Entry> base = new ArrayList<>();
    Set<String> known = new HashSet<>();
    Menu.Entry editing;     // the entry a long-press acted on (null = "More apps")

    // Grid bookkeeping.
    boolean gridKeep;       // keep the current focus across the next show(GRID)
    List<String> gridFav = new ArrayList<>();
    final List<Grid.Tile> gridAll = new ArrayList<>();

    // ============================================================= lifecycle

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

        // Counters (missed calls, unread SMS) and speed dial need read permissions. The setup app
        // normally grants them; if it hasn't, ask once and remember we asked — the home screen must
        // never block on a permission dialog on every launch.
        if (!prefs.getBoolean("rechteGefragt", false)) {
            List<String> want = new ArrayList<>();
            for (String p : new String[]{
                    android.Manifest.permission.READ_CALL_LOG, android.Manifest.permission.READ_SMS,
                    android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.CALL_PHONE,
                    android.Manifest.permission.READ_PHONE_STATE})
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) want.add(p);
            prefs.edit().putBoolean("rechteGefragt", true).apply();
            if (!want.isEmpty())
                try { requestPermissions(want.toArray(new String[0]), 1); permissionPrompt = true; }
                catch (Exception ignored) { }
        }
        if (!permissionPrompt) firstRun(); // otherwise after the dialog, never two dialogs at once
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        scan();
        firstRun();
    }

    /**
     * Launch the Helper app's first-run setup, exactly once, as long as the marker file is absent.
     * Setup writes the marker when it finishes; after that it stays reachable from its menu entry.
     */
    void firstRun() {
        if (prefs.getBoolean("einrichtungGezeigt", false)) return;
        prefs.edit().putBoolean("einrichtungGezeigt", true).apply();
        try {
            File mp02 = new File(android.os.Environment.getExternalStorageDirectory(), "MP02");
            if (new File(mp02, "eingerichtet.txt").exists()) return;
        } catch (Exception ignored) { }
        try {
            startActivity(new Intent()
                .setClassName(HELPER, "de.schlenstedt.mp02.helfer.Ersteinrichtung")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) { } // no Helper installed: carry on as the home screen
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);

        IntentFilter f = new IntentFilter(Intent.ACTION_TIME_TICK);
        for (String a : new String[]{
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_BATTERY_CHANGED,
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF, Intent.ACTION_AIRPLANE_MODE_CHANGED,
                AudioManager.RINGER_MODE_CHANGED_ACTION, WifiManager.WIFI_STATE_CHANGED_ACTION,
                BluetoothAdapter.ACTION_STATE_CHANGED, "android.net.wifi.WIFI_AP_STATE_CHANGED"})
            f.addAction(a);
        registerReceiver(systemEvents, f);
        try { getContentResolver().registerContentObserver(CallLog.Calls.CONTENT_URI, true, countObserver); } catch (Exception ignored) { }
        try { getContentResolver().registerContentObserver(Uri.parse("content://sms"), true, countObserver); } catch (Exception ignored) { }

        screenOff = !((PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
        service = -1;
        listenToRadio(true);
        scan();
        Counter.onChange = () -> h.post(refreshCounters);

        switch (screen) {
            case GRID: buildGrid(); break;
            case MENU: buildMenu(); break;
            case STATUS: status(false); break;
            case NOTIFICATIONS: notifications(); break;
        }
        clock.invalidate();
    }

    @Override protected void onPause() {
        super.onPause();
        try { unregisterReceiver(systemEvents); } catch (Exception ignored) { }
        try { getContentResolver().unregisterContentObserver(countObserver); } catch (Exception ignored) { }
        listenToRadio(false);
        Counter.onChange = null;
        h.removeCallbacksAndMessages(null);
    }

    @Override protected void onDestroy() {
        try { unregisterReceiver(counterReceiver); } catch (Exception ignored) { }
        super.onDestroy();
    }

    /** Home key: return to the clock, with the menu scrolled back to the top for next time. */
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        menuSel = 0;
        show(IDLE);
    }

    // ============================================================= system events

    private final BroadcastReceiver systemEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (a == null) return;
            switch (a) {
                case Intent.ACTION_SCREEN_OFF:
                    screenOff = true;
                    if (screen != IDLE) show(IDLE);
                    return;
                case Intent.ACTION_SCREEN_ON:
                    screenOff = false;
                    scan();
                    break;
                case Intent.ACTION_TIME_TICK:
                case Intent.ACTION_TIME_CHANGED:
                case Intent.ACTION_TIMEZONE_CHANGED:
                    redraw();
                    return;
                case Intent.ACTION_BATTERY_CHANGED:
                    if (!readBattery(i)) return; // nothing we show changed (e.g. only voltage)
                    break;
            }
            if (screen == STATUS) status(false); else redraw();
        }
    };

    /** Pull the battery fields out of a sticky ACTION_BATTERY_CHANGED; return true if anything shown changed. */
    private boolean readBattery(Intent i) {
        int scale = Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / scale;
        int plug = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        boolean isFull = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_FULL;
        boolean isUsb = plug == BatteryManager.BATTERY_PLUGGED_USB;
        boolean isCharging = plug != 0;
        if (level == battery && isCharging == charging && isFull == full && isUsb == usb) return false;
        battery = level; charging = isCharging; full = isFull; usb = isUsb;
        return true;
    }

    private final Runnable rescan = this::scan;
    private final ContentObserver countObserver = new ContentObserver(h) {
        @Override public void onChange(boolean self) {
            h.removeCallbacks(rescan);
            h.postDelayed(rescan, 800); // coalesce bursts of call-log / SMS changes
        }
    };
    private final Runnable refreshCounters = () -> {
        if (screen == MENU) { menuSel = list.selected(); buildMenu(); }
        else if (screen == GRID) buildGrid();
    };
    private final Runnable settleStatus = () -> { if (screen == STATUS) status(false); };

    private final PhoneStateListener radio = new PhoneStateListener() {
        @Override public void onServiceStateChanged(ServiceState s) {
            int d = s == null ? -1 : s.getState();
            if (d == service) return;
            service = d;
            if (screen == STATUS) status(false); else redraw();
        }
        @Override public void onSignalStrengthsChanged(SignalStrength s) {
            int l = s == null ? -1 : s.getLevel();
            if (l == signal) return;
            signal = l;
            if (screen == STATUS) status(false);
        }
    };

    /** Service state is cheap enough to watch always; signal strength only matters in the status menu. */
    void listenToRadio(boolean on) {
        int mask = !on ? PhoneStateListener.LISTEN_NONE
            : PhoneStateListener.LISTEN_SERVICE_STATE
                | (screen == STATUS ? PhoneStateListener.LISTEN_SIGNAL_STRENGTHS : 0);
        try { tm.listen(radio, mask); } catch (Exception ignored) { }
    }

    // ============================================================= screen switching

    void show(int target) {
        if (target == MENU && inGrid()) target = GRID;
        screen = target;

        clock.setVisibility(target == IDLE ? View.VISIBLE : View.GONE);
        list.setVisibility(target == IDLE || target == GRID ? View.GONE : View.VISIBLE);
        grid.setVisibility(target == GRID ? View.VISIBLE : View.GONE);
        header.setVisibility(target == NOTIFICATIONS ? View.VISIBLE : View.GONE);

        list.hint = "";
        list.status("");

        switch (target) {
            case GRID:
                if (!gridKeep) { grid.focus = 0; grid.mode = Grid.TILES; }
                gridKeep = false;
                buildGrid();
                grid.requestFocus();
                break;
            case MENU: buildMenu(); break;
            case STATUS: status(true); break;
            case NOTIFICATIONS: notifications(); break;
        }
        if (!isFinishing()) listenToRadio(true);
        (target == IDLE ? clock : target == GRID ? grid : list).requestFocus();
    }

    void redraw() {
        if (screenOff) return;
        if (screen == IDLE) clock.invalidate();
        else if (screen == NOTIFICATIONS) header.invalidate();
    }

    /** A brief message: on the idle screen as the top line for a few seconds, elsewhere as a status line. */
    void notice(String s) {
        if (screen == IDLE) {
            flash = s;
            flashAt = SystemClock.uptimeMillis();
            clock.invalidate();
            h.postDelayed(clock::invalidate, 3100);
        } else {
            list.status(s);
        }
    }

    // ============================================================= app menu

    /** First installed-and-enabled package from app[1..], or null if none is present. */
    String pkg(String[] app) {
        PackageManager pm = getPackageManager();
        for (int i = 1; i < app.length; i++) {
            try {
                if (pm.getApplicationInfo(app[i], 0).enabled && pm.getLaunchIntentForPackage(app[i]) != null)
                    return app[i];
            } catch (PackageManager.NameNotFoundException ignored) { }
        }
        return null;
    }

    /** Resolve {@link #APPS} against what is installed and remember every package it covers. */
    void loadBase() {
        List<Menu.Entry> b = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        seen.add(getPackageName());
        String[] names = getResources().getStringArray(R.array.app_names);
        for (int j = 0; j < APPS.length; j++) {
            String[] row = APPS[j];
            for (int i = 1; i < row.length; i++) seen.add(row[i]); // so replaced apps aren't listed twice
            String p = pkg(row);
            if (p != null) {
                String name = j < names.length ? names[j] : row[0];
                b.add(new Menu.Entry(p, name, getPackageManager().getLaunchIntentForPackage(p)));
            }
        }
        base = b;
        known = seen;
    }

    void buildMenu() {
        loadBase();
        inMenu = menu.entries(base, known);
        List<Ui.Item> rows = new ArrayList<>();
        for (Menu.Entry e : inMenu) {
            String label = (e.digit > 0 ? e.digit + "  " : "") + e.name;
            Ui.Item row = new Ui.Item(label, null, e);
            int n = counter(e.pkg);
            if (n > 0) row.right = n > 99 ? "99+" : String.valueOf(n);
            rows.add(row);
        }
        rows.add(new Ui.Item(getString(R.string.more_apps), null, "more"));
        list.set(rows, menuSel);
    }

    String[] viewNames() {
        return new String[]{
            getString(R.string.layout_favourites), getString(R.string.layout_numbered),
            getString(R.string.layout_usage), getString(R.string.layout_drawer)};
    }

    /** Counter for a menu/grid tile: Phone shows missed calls, Messages unread SMS, others their badge. */
    int counter(String p) {
        if (p.equals(PHONE) || p.equals("com.android.dialer")) return missedCalls;
        if (p.equals(MESSAGES) || p.equals("com.android.mms")) return unreadSms;
        return Counter.count(this, p);
    }

    void openEntry(Menu.Entry e) {
        menu.opened(e.pkg);
        open(e.intent);
    }

    /** The own order, independent of the active view. */
    List<Menu.Entry> order() { return menu.order(base, known); }

    // --- edit (long-press on a menu row) ---

    void edit(Menu.Entry e) {
        editing = e;
        screen = EDIT;
        int v = menu.view();
        List<Ui.Item> rows = new ArrayList<>();
        if (e != null) {
            if (v == Menu.FAVOURITES)
                for (int i = 1; i <= 3; i++) rows.add(new Ui.Item(getString(R.string.as_favourite, i), null, "fav" + i));
            if (v != Menu.USAGE) {
                rows.add(new Ui.Item(getString(R.string.move_up), null, "up"));
                rows.add(new Ui.Item(getString(R.string.move_down), null, "down"));
            }
            rows.add(new Ui.Item(getString(R.string.hide), null, "remove"));
        }
        String[] n = viewNames();
        rows.add(new Ui.Item(getString(R.string.layout, n[v]),
            getString(R.string.layout_next, n[(v + 1) % Menu.VIEWS]), "ansicht"));
        list.hint = "";
        list.set(rows, 0);
    }

    void editChoice(String tag) {
        Menu.Entry e = editing;
        String p = e == null ? null : e.pkg;
        switch (tag) {
            case "fav1": case "fav2": case "fav3": {
                String[] current = {"", "", ""};
                for (Menu.Entry x : inMenu) if (x.digit >= 1 && x.digit <= 3) current[x.digit - 1] = x.pkg;
                menu.favourite(tag.charAt(3) - '1', p, current);
                break;
            }
            case "up":
            case "down":
                menu.shift(order(), p, tag.equals("up") ? -1 : 1);
                break;
            case "remove":
                menu.hide(p);
                deferredStatus = getString(R.string.hidden);
                break;
            case "ansicht":
                menu.view((menu.view() + 1) % Menu.VIEWS);
                menuSel = 0;
                if (menu.view() == Menu.GRID) {
                    show(GRID);
                    grid.flash(getString(R.string.layout, viewNames()[Menu.GRID]));
                    return;
                }
                if (screen == EDIT && grid.getVisibility() == View.GONE) { show(MENU); return; }
                break;
        }
        screen = MENU;
        buildMenu();
        if (p != null && !tag.equals("remove") && !tag.equals("ansicht"))
            for (int i = 0; i < inMenu.size(); i++)
                if (inMenu.get(i).pkg.equals(p)) { menuSel = i; list.set(list.items(), i); }
        if (deferredStatus != null) { list.status(deferredStatus); deferredStatus = null; }
    }

    // --- more apps ---

    void moreApps() {
        screen = MORE;
        List<Ui.Item> rows = new ArrayList<>();
        for (Menu.Entry e : menu.more(inMenu)) rows.add(new Ui.Item(e.name, null, e));
        if (!gridAlways()) {
            int v = menu.view();
            String[] n = viewNames();
            rows.add(new Ui.Item(getString(R.string.layout, n[v]),
                getString(R.string.layout_next, n[(v + 1) % Menu.VIEWS]), "ansicht"));
        }
        list.hint = getString(R.string.more_apps_hint);
        list.set(rows, 0);
    }

    /** Bring an app from "More apps" (back) into the menu. */
    void moreAdd(Ui.Item row) {
        if (row == null || !(row.tag instanceof Menu.Entry)) return;
        Menu.Entry e = (Menu.Entry) row.tag;
        menu.add(e.pkg);
        if (inGrid()) { show(GRID); grid.flash(getString(R.string.added, e.name)); return; }
        screen = MENU;
        buildMenu();
        list.status(getString(R.string.added, e.name));
    }

    // ============================================================= app grid

    void buildGrid() {
        loadBase();
        List<Menu.Entry> order = menu.order(base, known);
        inMenu = order;
        gridFav = menu.gridFav(order);

        java.util.Map<String, Menu.Entry> byPkg = new java.util.HashMap<>();
        for (Menu.Entry e : order) byPkg.put(e.pkg, e);

        List<Grid.Tile> tiles = new ArrayList<>();
        gridAll.clear();
        for (String p : menu.slots(order)) {
            Menu.Entry e = byPkg.get(p);
            Grid.Tile t = e == null ? null : new Grid.Tile(e, e.name, counter(e.pkg), gridFav.contains(e.pkg));
            tiles.add(t);
            if (t != null) gridAll.add(t);
        }

        grid.title = getString(R.string.grid_title);
        grid.hiddenCount = menu.more(order).size();
        grid.texts = new String[]{
            getString(R.string.opt_title), getString(R.string.opt_fav_add), getString(R.string.opt_move),
            getString(R.string.opt_hide), getString(R.string.move_title), getString(R.string.move_place),
            getString(R.string.opt_fav_remove), getString(R.string.opt_info), getString(R.string.index_title),
            getString(R.string.grid_empty), getString(R.string.index_right), getString(R.string.index_apps),
            getString(R.string.index_hidden), getString(R.string.search_title), getString(R.string.search_hint),
            getString(R.string.search_none), getString(R.string.search_keys)};
        grid.set(tiles);
        if (grid.mode == Grid.SEARCH) grid.runSearch(gridAll);
    }

    /** Move the focus onto the tile for package p. */
    void gridFocusOn(String p) {
        for (int i = 0; i < grid.slots.size(); i++) {
            Grid.Tile t = grid.slots.get(i);
            if (t != null && t.e.pkg.equals(p)) { grid.focus = i; break; }
        }
        grid.invalidate();
    }

    void gridFavorite(Grid.Tile t) {
        if (t == null) return;
        List<String> f = new ArrayList<>(gridFav);
        boolean was = f.remove(t.e.pkg);
        if (!was) f.add(t.e.pkg);
        menu.gridFavSet(f);
        buildGrid();
        gridFocusOn(t.e.pkg);
        grid.flash(getString(was ? R.string.grid_unfav : R.string.grid_fav, t.name));
    }

    /** Confirm a move by swapping the two slots (never overwriting). */
    void gridDrop() {
        List<String> slots = new ArrayList<>();
        for (Grid.Tile t : grid.slots) slots.add(t == null ? "" : t.e.pkg);
        int from = grid.focus, to = grid.target;
        while (slots.size() <= to) slots.add("");
        String moved = slots.get(from);
        slots.set(from, slots.get(to));
        slots.set(to, moved);
        menu.slotsSet(slots);
        grid.mode = Grid.TILES;
        buildGrid();
        gridFocusOn(moved);
        Grid.Tile t = grid.current();
        if (t != null)
            grid.flash(getString(R.string.moved, t.name, Grid.two(grid.page() + 1), grid.focus % Grid.PER_PAGE + 1));
    }

    void gridHide(Grid.Tile t) {
        menu.hide(t.e.pkg);
        int wasAt = grid.focus;
        grid.mode = Grid.TILES;
        buildGrid();
        int next = grid.occupied(Math.min(wasAt, grid.slots.size() - 1), 1);
        if (next >= 0) grid.focus = next;
        grid.flash(getString(R.string.drawer_hidden, t.name));
    }

    void appInfo(Grid.Tile t) {
        open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", t.e.pkg, null)));
    }

    void gridOpen(Grid.Tile t) {
        if (t != null) openEntry(t.e);
    }

    /**
     * Grid keys. One-shot actions (open, digits) fire on release and only when the key wasn't
     * repeating, so holding a button never triggers twice; ▲/▼ are the only keys that repeat.
     * {@code phase}: 0 = down, 1 = long-press, 2 = up.
     */
    boolean gridKey(int code, KeyEvent e, int phase) {
        boolean dot = dot(code);
        char z = digit(code);

        if (phase == 0) {
            if (e.getRepeatCount() == 0) held = false;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP: grid.move(-1); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN: grid.move(1); return true;
                case KeyEvent.KEYCODE_BACK:
                    if (e.getRepeatCount() > 0) return true;
                    switch (grid.mode) {
                        case Grid.SEARCH:
                            if (!grid.search.isEmpty()) {
                                grid.search = grid.search.substring(0, grid.search.length() - 1);
                                grid.runSearch(gridAll);
                                return true;
                            }
                            grid.mode = Grid.TILES; grid.invalidate(); return true;
                        case Grid.OPTIONS: case Grid.MOVE: case Grid.INDEX:
                            grid.mode = Grid.TILES; grid.invalidate(); return true;
                    }
                    show(IDLE);
                    return true;
            }
            if (e.getRepeatCount() == 0) e.startTracking();
            return true;
        }
        if (phase == 1) { held = true; return true; }

        boolean brief = e.isTracking() && !e.isCanceled() && !held;
        if (!brief) return true;

        switch (grid.mode) {
            case Grid.OPTIONS: {
                int choice = dot ? grid.optFocus : (z >= '1' && z <= '4' ? z - '1' : -1);
                Grid.Tile t = grid.current();
                if (choice < 0 || t == null) return true;
                switch (choice) {
                    case 0: grid.mode = Grid.TILES; gridFavorite(t); break;
                    case 1: grid.mode = Grid.MOVE; grid.target = grid.focus; grid.invalidate(); break;
                    case 2: gridHide(t); break;
                    default: grid.mode = Grid.TILES; grid.invalidate(); appInfo(t);
                }
                return true;
            }
            case Grid.MOVE:
                if (dot) gridDrop();
                else if (z == '7') grid.flip(-1);
                else if (z == '9') grid.flip(1);
                else if (z >= '1' && z <= '6') { grid.target = grid.page() * Grid.PER_PAGE + (z - '1'); grid.invalidate(); }
                return true;
            case Grid.INDEX:
                if (z == '7') grid.flip(-1);
                else if (z == '9') grid.flip(1);
                else if (dot || (z >= '1' && z <= '6')) {
                    int i = dot ? grid.indexFocus : (grid.indexFocus / 4) * 4 + (z - '1');
                    if (z >= '5') return true; // four tiles per index page
                    if (i < grid.pages()) {
                        grid.mode = Grid.TILES;
                        grid.focus = Math.max(0, grid.occupied(i * Grid.PER_PAGE, 1));
                        grid.invalidate();
                    } else if (i == grid.pages()) { // the "Hidden & system" tile
                        grid.mode = Grid.TILES;
                        menuSel = 0;
                        screen = MORE;
                        grid.setVisibility(View.GONE);
                        list.setVisibility(View.VISIBLE);
                        moreApps();
                    }
                }
                return true;
            case Grid.SEARCH:
                if (dot) {
                    Grid.Tile t = grid.currentMatch();
                    if (t != null) { grid.mode = Grid.TILES; gridOpen(t); }
                } else if (z >= '2' && z <= '9') {
                    grid.search += z;
                    grid.runSearch(gridAll);
                }
                return true;
        }

        // Normal tiles view.
        if (dot) gridOpen(grid.current());
        else if (z >= '1' && z <= '6') { Grid.Tile t = grid.tile(z - '1'); if (t != null) gridOpen(t); }
        else if (z == '7') grid.flip(-1);
        else if (z == '9') grid.flip(1);
        else if (z == '8') { grid.mode = Grid.SEARCH; grid.search = ""; grid.runSearch(gridAll); }
        else if (z == '0') { grid.mode = Grid.INDEX; grid.indexFocus = grid.page(); grid.invalidate(); }
        else if (code == KeyEvent.KEYCODE_STAR) gridFavorite(grid.current());
        else if (code == KeyEvent.KEYCODE_POUND && grid.current() != null) {
            grid.mode = Grid.OPTIONS; grid.optFocus = 0; grid.invalidate();
        }
        return true;
    }

    // ============================================================= status menu (▲)

    void status(boolean first) {
        final String ON = getString(R.string.turn_on), OFF = getString(R.string.turn_off);
        List<Ui.Item> rows = new ArrayList<>();

        if (usb)
            rows.add(new Ui.Item(getString(R.string.usb_connection),
                getString(usbSync() ? R.string.sync_mode : R.string.charge_only), "usb"));
        if (tetheringAllowed()) {
            boolean on = hotspot();
            rows.add(new Ui.Item(getString(on ? R.string.tethering_on : R.string.tethering_off), on ? OFF : ON, "tether"));
        }

        rows.add(new Ui.Item(getString(R.string.network_percent, airplaneMode() ? 0 : Math.max(0, signal) * 25), netTip(), "net"));

        int pct = battery >= 0 ? battery
            : ((BatteryManager) getSystemService(BATTERY_SERVICE)).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        rows.add(new Ui.Item(getString(R.string.battery_is, pct),
            getString(full ? R.string.full : charging ? R.string.charging : R.string.not_charging), "battery"));

        boolean silent = ringer() != AudioManager.RINGER_MODE_NORMAL;
        rows.add(new Ui.Item(getString(silent ? R.string.silent_on : R.string.silent_off), silent ? OFF : ON, "silent"));

        boolean airplane = airplaneMode();
        rows.add(new Ui.Item(getString(airplane ? R.string.airplane_on : R.string.airplane_off), airplane ? OFF : ON, "airplane"));

        BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
        if (bt != null)
            rows.add(new Ui.Item(getString(bt.isEnabled() ? R.string.bluetooth_on : R.string.bluetooth_off), bt.isEnabled() ? OFF : ON, "bt"));

        WifiManager wm = wifi();
        if (wm != null)
            rows.add(new Ui.Item(getString(wm.isWifiEnabled() ? R.string.wifi_on : R.string.wifi_off), wm.isWifiEnabled() ? OFF : ON, "wifi"));

        statusExtra(rows);
        if (start(HELPER) != null) rows.add(new Ui.Item(getString(R.string.helper), null, "helper"));

        // Keep the selection where it was; on first open rest it on the battery row.
        Ui.Item cur = list.current();
        Object keep = first || cur == null ? "battery" : cur.tag;
        int sel = 0;
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).tag.equals(keep)) sel = i;
        list.set(rows, sel);
    }

    int ringer() { return ((AudioManager) getSystemService(AUDIO_SERVICE)).getRingerMode(); }

    void toggle(String k) {
        if (statusToggle(k)) { status(false); return; }
        String msg = null;
        try {
            switch (k) {
                case "silent": msg = toggleSilent(); break;
                case "airplane": toggleAirplane(); break;
                case "bt": {
                    BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
                    if (bt == null) break;
                    boolean on = bt.isEnabled();
                    if (on ? bt.disable() : bt.enable()) msg = getString(on ? R.string.bluetooth_off : R.string.bluetooth_on);
                    else openSetting(k);
                    break;
                }
                case "wifi": {
                    WifiManager wm = wifi();
                    boolean on = wm.isWifiEnabled();
                    if (wm.setWifiEnabled(!on)) msg = getString(on ? R.string.wifi_off : R.string.wifi_on);
                    else openSetting(k);
                    break;
                }
                case "tether": {
                    boolean on = hotspot();
                    if (hotspotSet(!on)) msg = getString(on ? R.string.tethering_off : R.string.tethering_on);
                    else openSetting(k); // needs system permission: fall back to the settings page
                    break;
                }
                case "battery": return;
                default: openSetting(k); return; // net, usb, helper
            }
        } catch (Exception e) {
            openSetting(k);
            return;
        }
        if (screen == IDLE) {
            if (msg != null) notice(msg);
        } else {
            status(false);
            h.postDelayed(settleStatus, 700); // Wi-Fi / Bluetooth report their new state a moment later
        }
    }

    /** Held Dot in the status menu (or a fallback when a direct toggle isn't allowed): open the setting. */
    boolean openSetting(String k) {
        switch (k) {
            case "net": return open(comp("com.android.phone", "com.android.phone.MobileNetworkSettings"),
                new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            case "battery": return open(new Intent(Intent.ACTION_POWER_USAGE_SUMMARY));
            case "silent": return open(new Intent(Settings.ACTION_SOUND_SETTINGS));
            case "airplane": return open(new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS), new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            case "bt": return open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            case "wifi": return open(new Intent(Settings.ACTION_WIFI_SETTINGS));
            case "tether": return open(
                comp(SETTINGS, "com.android.settings.Settings$TetheringSettingsActivity"),
                comp(SETTINGS, "com.android.settings.TetherSettings"),
                new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            case "usb": return open(comp(SETTINGS, "com.android.settings.OptionUsbDiffActivity")
                .putExtra("other", usbSync() ? "Sync mode" : "Charging"));
            case "helper": return open(start(HELPER));
        }
        return false;
    }

    /** On → off; off → vibrate or silent, depending on "vibrate when ringing". */
    String toggleSilent() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) {
            am.setRingerMode(AudioManager.RINGER_MODE_NORMAL);
            return getString(R.string.silent_off);
        }
        boolean vibrate = Settings.System.getInt(getContentResolver(), "vibrate_when_ringing", 0) == 1;
        try { am.setRingerMode(vibrate ? AudioManager.RINGER_MODE_VIBRATE : AudioManager.RINGER_MODE_SILENT); }
        catch (SecurityException e) { am.setRingerMode(AudioManager.RINGER_MODE_VIBRATE); } // no DND access
        return getString(R.string.silent_on);
    }

    boolean airplaneMode() {
        return Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) == 1;
    }

    /** Flip airplane mode through the hidden API (system permission); otherwise open the settings page. */
    void toggleAirplane() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            ConnectivityManager.class.getMethod("setAirplaneMode", boolean.class).invoke(cm, !airplaneMode());
        } catch (Throwable t) {
            openSetting("airplane");
        }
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

    /** Punkt can hide tethering behind a vendor property. */
    boolean tetheringAllowed() {
        String v = sysProp("persist.vendor.oem.function.tethering");
        return v == null || v.isEmpty() || v.equals("enabled");
    }

    static String sysProp(String key) {
        try { return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key); }
        catch (Throwable t) { return null; }
    }

    boolean usbSync() { return Settings.System.getInt(getContentResolver(), "plugged_int_usb", 0) != 0; }

    /** Operator name, with the radio generation appended when it differs. */
    String netTip() {
        String op = null;
        try { op = tm.getNetworkOperatorName(); } catch (Exception ignored) { }
        if (airplaneMode() || op == null || op.isEmpty()) return getString(R.string.not_available);
        String gen = netType();
        return gen == null || gen.equals(op) ? op : op + " " + gen;
    }

    String netType() {
        try {
            NetworkInfo ni = ((ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).getActiveNetworkInfo();
            if (ni == null || !ni.isConnected()) return null;
            if (ni.getType() == ConnectivityManager.TYPE_WIFI) return "Wi-Fi";
            if (ni.getType() != ConnectivityManager.TYPE_MOBILE) return null;
            switch (ni.getSubtype()) {
                case TelephonyManager.NETWORK_TYPE_GPRS: case TelephonyManager.NETWORK_TYPE_EDGE:
                case TelephonyManager.NETWORK_TYPE_CDMA: case TelephonyManager.NETWORK_TYPE_1xRTT:
                case TelephonyManager.NETWORK_TYPE_IDEN: return "2G";
                case TelephonyManager.NETWORK_TYPE_LTE: return "4G";
                case TelephonyManager.NETWORK_TYPE_UNKNOWN: return null;
                default: return "3G";
            }
        } catch (Exception e) {
            return null;
        }
    }

    // ============================================================= notifications (▼)

    List<Ui.Item> entries() {
        List<Ui.Item> rows = new ArrayList<>();
        if (missedCalls > 0) rows.add(new Ui.Item(callsText(), null, "calls"));
        if (unreadSms > 0) rows.add(new Ui.Item(smsText(), null, "sms"));
        AlarmManager.AlarmClockInfo next = null;
        try { next = ((AlarmManager) getSystemService(ALARM_SERVICE)).getNextAlarmClock(); } catch (Exception ignored) { }
        if (next != null) {
            Date d = new Date(next.getTriggerTime());
            String at = new SimpleDateFormat(DateFormat.is24HourFormat(this) ? "HH:mm" : "h:mm a", Locale.getDefault()).format(d);
            rows.add(new Ui.Item(getString(R.string.alarm_at, at), relativeDay(next.getTriggerTime()), "alarm"));
        }
        return rows;
    }

    String callsText() { return getResources().getQuantityString(R.plurals.missed_calls, missedCalls, missedCalls); }
    String smsText() { return getResources().getQuantityString(R.plurals.new_messages, unreadSms, unreadSms); }

    /** "Today" / "Tomorrow" / a date, relative to now. */
    String relativeDay(long t) {
        Calendar now = Calendar.getInstance(), then = Calendar.getInstance();
        then.setTimeInMillis(t);
        int d = then.get(Calendar.DAY_OF_YEAR) - now.get(Calendar.DAY_OF_YEAR)
            + 365 * (then.get(Calendar.YEAR) - now.get(Calendar.YEAR));
        if (d == 0) return getString(R.string.today);
        if (d == 1) return getString(R.string.tomorrow);
        return new SimpleDateFormat(getString(R.string.long_date_pattern), Locale.getDefault()).format(new Date(t));
    }

    void notifications() {
        List<Ui.Item> rows = entries();
        if (rows.isEmpty()) { if (screen == NOTIFICATIONS) show(IDLE); return; }
        int sel = screen == NOTIFICATIONS && list.size() == rows.size() ? list.selected() : 0;
        list.set(rows, sel);
        header.invalidate();
    }

    void openNotification(String k) {
        switch (k) {
            case "calls": callLog(); break;
            case "sms": open(start(MESSAGES), comp("com.android.mms", "com.android.mms.ui.ConversationListMain"), start("com.android.mms")); break;
            case "alarm": open(start(ALARM), comp("com.android.deskclock", "com.android.deskclock.AlarmMain"), new Intent(AlarmClock.ACTION_SHOW_ALARMS)); break;
        }
    }

    // ============================================================= counting (no service)

    /**
     * Count missed calls and unread SMS off the UI thread (two cross-process queries), and let a
     * subclass read whatever else it needs in the same pass. Runs on resume, on screen-on, and when
     * the call log or inbox changes — never as a standing service.
     */
    void scan() {
        final Context c = getApplicationContext();
        new Thread(() -> {
            final int calls = count(c, CallLog.Calls.CONTENT_URI,
                CallLog.Calls.TYPE + "=" + CallLog.Calls.MISSED_TYPE + " AND " + CallLog.Calls.NEW + "=1");
            final int sms = count(c, Uri.parse("content://sms/inbox"), "read=0");
            scanExtra(c);
            runOnUiThread(() -> {
                if (calls == missedCalls && sms == unreadSms) return;
                missedCalls = calls;
                unreadSms = sms;
                if (screen == NOTIFICATIONS) notifications();
                else if (screen == MENU) { menuSel = list.selected(); buildMenu(); }
                else if (screen == GRID) buildGrid();
                redraw();
            });
        }).start();
    }

    static int count(Context c, Uri u, String where) {
        try (Cursor cur = c.getContentResolver().query(u, new String[]{"_id"}, where, null, null)) {
            return cur == null ? 0 : cur.getCount();
        } catch (Exception e) {
            return 0;
        }
    }

    // ============================================================= launching & dialling

    static Intent comp(String pkg, String cls) { return new Intent(Intent.ACTION_MAIN).setClassName(pkg, cls); }

    /** Launch intent for an installed, enabled package, or null. */
    Intent start(String pkg) {
        try {
            return getPackageManager().getApplicationInfo(pkg, 0).enabled
                ? getPackageManager().getLaunchIntentForPackage(pkg) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The same intent aimed at a specific package, if that package can handle it; otherwise null. */
    Intent aimedAt(Intent i, String pkg) {
        Intent j = new Intent(i).setPackage(pkg);
        try { return getPackageManager().resolveActivity(j, 0) != null ? j : null; } catch (Exception e) { return null; }
    }

    /** Try each candidate in turn; null candidates are skipped. Returns whether one started. */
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
        open(aimedAt(d, PHONE), d);
    }

    void call(Uri u) {
        Intent c = new Intent(Intent.ACTION_CALL, u);
        Intent own = aimedAt(c, PHONE);
        try { startActivity(new Intent(own != null ? own : c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception e) { if ("tel".equals(u.getScheme())) dial(u.getSchemeSpecificPart()); }
    }

    void callLog() {
        Intent v = new Intent(Intent.ACTION_VIEW).setType(CallLog.Calls.CONTENT_TYPE);
        open(aimedAt(v, PHONE), comp("com.android.dialer", "com.android.dialer.app.calllog.CallLogActivity"), v);
    }

    boolean inCall() {
        try { return tm.getCallState() != TelephonyManager.CALL_STATE_IDLE; } catch (Exception e) { return false; }
    }

    /** Return to an ongoing call: our phone app shows the in-call screen on CALL_BUTTON. */
    void toCall() {
        Intent c = new Intent("android.intent.action.CALL_BUTTON");
        open(aimedAt(c, PHONE), c);
    }

    /** Broadcast to Punkt's settings to call voicemail; with no receiver, dial it directly. */
    void voicemail() {
        Intent b = new Intent("launcher.intent.action.CALL_VOICEMAIL").setPackage(SETTINGS);
        try { if (!getPackageManager().queryBroadcastReceivers(b, 0).isEmpty()) { sendBroadcast(b); return; } }
        catch (Exception ignored) { }
        call(Uri.parse("voicemail:"));
    }

    void newMessage(String number) {
        Intent s = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + (number == null ? "" : Uri.encode(number))));
        open(aimedAt(s, MESSAGES), s);
    }

    void newContact() {
        Intent n = new Intent(Intent.ACTION_INSERT).setType(ContactsContract.RawContacts.CONTENT_TYPE);
        open(aimedAt(n, CONTACTS), n);
    }

    /**
     * Speed dial (hold 2–9). Punkt stores {@code shortcut_N} as "type/..." : 0 call, 1 SMS, 2 new SMS,
     * 3 new note, 4 new contact, 5 voicemail, 6 app, 7 Bluetooth, 8 Wi-Fi, 9 tethering. With no Punkt
     * entry, fall back to our own contacts app's speed dial (Settings.Global mp02_kurzN, same as the dialer).
     */
    /** Starts Ask listening while 1 is still held; false when Ask is not installed. */
    boolean ask() {
        Intent v = start("com.repunkt.ask");
        if (v == null) return false;
        v.putExtra("listen", true);
        v.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(v); } catch (Exception e) { return false; }
        return true;
    }

    void speedDial(int n) {
        if (n == 1) { voicemail(); return; }
        String s = null;
        try { s = Settings.System.getString(getContentResolver(), "shortcut_" + n); } catch (Exception ignored) { }
        if (s == null || s.isEmpty()) {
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
            case '5': voicemail(); break;
            case '6': { String[] p = s.split("/"); if (p.length >= 3) open(comp(p[1], p[2])); break; }
            case '7': toggle("bt"); break;
            case '8': toggle("wifi"); break;
            case '9': toggle("tether"); break;
            default: dial(String.valueOf(n));
        }
    }

    /** The number after the last "/" in a Punkt shortcut is a raw_contact_id. */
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

    // ============================================================= keys

    static char digit(int c) {
        if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) return (char) ('0' + c - KeyEvent.KEYCODE_0);
        if (c == KeyEvent.KEYCODE_STAR) return '*';
        if (c == KeyEvent.KEYCODE_POUND) return '#';
        return 0;
    }

    static boolean dot(int c) { return c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER; }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_HOME) return true;
        if (screen == GRID) return gridKey(c, e, 0);
        if (e.getRepeatCount() == 0) held = false;
        if (screen != IDLE) return listKey(c, e);

        if (dot(c)) { if (e.getRepeatCount() == 0) show(MENU); return true; }
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: show(STATUS); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: if (!entries().isEmpty()) show(NOTIFICATIONS); return true;
            case KeyEvent.KEYCODE_CALL: case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_F1: case KeyEvent.KEYCODE_F3:
                if (e.getRepeatCount() == 0) e.startTracking();
                return true;
        }
        if (digit(c) != 0) { if (e.getRepeatCount() == 0) e.startTracking(); return true; } // decided on up / long-press
        return super.onKeyDown(c, e);
    }

    boolean listKey(int c, KeyEvent e) {
        if (dot(c)) {
            if (e.getRepeatCount() > 0) return true;
            // Status, menu and More decide on release (short = act, long = settings/edit).
            if (screen == STATUS || screen == MENU || screen == MORE) { e.startTracking(); return true; }
            Ui.Item it = list.current();
            if (it == null) return true;
            if (screen == EDIT) editChoice((String) it.tag);
            else openNotification((String) it.tag);
            return true;
        }
        // # acts on the current entry the same way everywhere: add from More, edit in the menu.
        if (c == KeyEvent.KEYCODE_POUND && (screen == MENU || screen == MORE)) {
            Ui.Item it = list.current();
            if (it != null && it.tag instanceof Menu.Entry) {
                if (screen == MORE) moreAdd(it);
                else { menuSel = list.selected(); edit((Menu.Entry) it.tag); }
            }
            return true;
        }
        if (screen == MENU) {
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
                if (screen == NOTIFICATIONS && list.selected() == 0) { show(IDLE); return true; }
                list.move(-1); afterMove(); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                list.move(1); afterMove(); return true;
            case KeyEvent.KEYCODE_BACK:
                if ((screen == MORE || screen == EDIT) && inGrid()) { gridKeep = true; show(GRID); return true; }
                if (screen == EDIT || screen == MORE) { screen = MENU; buildMenu(); return true; }
                show(IDLE); return true;
        }
        return true;
    }

    void afterMove() {
        if (screen == MENU) menuSel = list.selected();
        if (screen == NOTIFICATIONS) header.invalidate();
    }

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        if (screen == GRID) return gridKey(c, e, 1);

        if (screen == STATUS && dot(c)) {
            held = true;
            Ui.Item it = list.current();
            if (it != null) openSetting((String) it.tag);
            return true;
        }
        if ((screen == MENU || screen == MORE) && dot(c)) {
            held = true;
            Ui.Item it = list.current();
            if (it == null) return true;
            if (screen == MORE) moreAdd(it);
            else { menuSel = list.selected(); edit(it.tag instanceof Menu.Entry ? (Menu.Entry) it.tag : null); }
            return true;
        }
        if (screen != IDLE) return false;

        held = true;
        switch (c) {
            case KeyEvent.KEYCODE_POUND: notice(toggleSilent()); return true; // hold # = silent toggle
            case KeyEvent.KEYCODE_STAR: case KeyEvent.KEYCODE_CALL: case KeyEvent.KEYCODE_BACK: return true;
            case KeyEvent.KEYCODE_F3: newContact(); return true;
            case KeyEvent.KEYCODE_F1: { // Signal if present, otherwise a new SMS
                Intent p = start("org.thoughtcrime.securesms");
                if (p != null) open(p); else newMessage(null);
                return true;
            }
        }
        char z = digit(c);
        if (z == '0') { dial("+"); return true; }
        if (z == '1' && ask()) return true; // hold 1 = ask a question (the Ask app), when it is installed
        if (z >= '1' && z <= '9') { speedDial(z - '0'); return true; }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        if (screen == GRID) return gridKey(c, e, 2);
        boolean brief = e.isTracking() && !e.isCanceled() && !held;

        if (screen == STATUS && dot(c)) {
            Ui.Item it = list.current();
            if (brief && it != null) toggle((String) it.tag);
            return true;
        }
        if ((screen == MENU || screen == MORE) && dot(c)) {
            Ui.Item it = list.current();
            if (!brief || it == null) return true;
            if (it.tag instanceof Menu.Entry) {
                if (screen == MENU) menuSel = list.selected();
                openEntry((Menu.Entry) it.tag);
            } else if ("more".equals(it.tag)) {
                menuSel = list.selected();
                moreApps();
            } else if ("ansicht".equals(it.tag)) {
                menu.view((menu.view() + 1) % Menu.VIEWS);
                menuSel = 0;
                String name = viewNames()[menu.view()];
                show(MENU);
                if (screen == GRID) grid.flash(getString(R.string.layout, name)); else list.status(getString(R.string.layout, name));
            }
            return true;
        }
        if (screen != IDLE || !brief) return super.onKeyUp(c, e);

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

    // ============================================================= idle screen

    String weekday(Date d) {
        String w = new SimpleDateFormat("EEE", Locale.getDefault()).format(d);
        return w.endsWith(".") ? w.substring(0, w.length() - 1) : w;
    }

    String date(Date d) { return new SimpleDateFormat(getString(R.string.idle_date_pattern), Locale.getDefault()).format(d); }

    String time(Date d) { return new SimpleDateFormat(DateFormat.is24HourFormat(this) ? "H:mm" : "h:mm", Locale.getDefault()).format(d); }

    /** The default idle screen: a big clock, the weekday and date, and up to three status lines. */
    final class Clock extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k;

        Clock(Context c) {
            super(c);
            k = Ui.scale(c);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
            p.setTypeface(Ui.FONT);
        }

        @Override protected void onDraw(Canvas c) {
            if (drawIdle(c, this)) return; // a subclass drew its own idle screen
            c.drawColor(Ui.BG);
            Date now = new Date();

            // A phone with no network reads 1970/2018 until the time is set — show dashes, not a wrong 00:00.
            boolean timeSet = now.getTime() > 1704067200000L;
            String t = timeSet ? time(now) : "--:--";

            p.setColor(Ui.FG);
            p.setTextSize(77 * k);
            c.drawText(t, 5 * k, 120 * k, p);
            float right = 5 * k + p.measureText(t);
            if (!DateFormat.is24HourFormat(getContext())) {
                p.setTextSize(16 * k);
                String ampm = Calendar.getInstance().get(Calendar.AM_PM) == Calendar.AM ? "AM" : "PM";
                c.drawText(ampm, right + 2 * k, 120 * k, p);
                right += 2 * k + p.measureText("PM");
            }

            p.setTextSize(24 * k);
            float dx = Math.max(225 * k, right + 12 * k);
            if (timeSet) {
                c.drawText(weekday(now), dx, 87 * k, p);
                c.drawText(date(now), dx, 119 * k, p);
            }

            p.setTextSize(Ui.ROW_T * k);
            p.setColor(Ui.DIM);
            float y = 162 * k;
            for (String s : statusLines()) {
                if (y > getHeight() - 4 * k) break;
                c.drawText(Ui.fit(p, s, getWidth() - Ui.ROW_X - 4), Ui.ROW_X, y, p);
                y += Ui.ROW_H * k;
            }
        }

        /** Up to three lines: a transient notice, counters, a network issue, charging/low battery, silent. */
        List<String> statusLines() {
            List<String> z = new ArrayList<>();
            if (flash != null && SystemClock.uptimeMillis() - flashAt < 3000) z.add(flash);

            if (missedCalls > 0 && unreadSms > 0) z.add(getString(R.string.n_notifications, missedCalls + unreadSms));
            else if (missedCalls > 0) z.add(callsText());
            else if (unreadSms > 0) z.add(smsText());

            String issue = netNotice();
            if (issue != null) z.add(issue);

            if (full || (charging && battery == 100)) z.add(getString(R.string.fully_charged));
            else if (charging && battery >= 0) z.add(getString(R.string.charging_percent, battery));
            else if (battery >= 0 && battery <= 5) z.add(getString(R.string.very_low_battery, battery));
            else if (battery >= 0 && battery <= 10) z.add(getString(R.string.low_battery, battery));

            if (z.size() < 3 && ringer() != AudioManager.RINGER_MODE_NORMAL) z.add(getString(R.string.silent_on));
            return z;
        }
    }

    /** A reason the network can't be used, or null when it's fine. */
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

    /** A small clock above the notification list, sitting just over the first row. */
    final class Header extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k;

        Header(Context c) { super(c); k = Ui.scale(c); p.setTypeface(Ui.FONT); }

        @Override protected void onDraw(Canvas c) {
            float y = (Ui.HEAD - (list.selected() + 1) * Ui.ROW_H + Ui.ROW_H * 0.72f) * k;
            if (y < 20 * k) return;
            Date d = new Date();
            p.setTextSize(Ui.ROW_T * k);
            p.setColor(Ui.DIM);
            c.drawText(Ui.fit(p, time(d) + "   " + weekday(d) + " " + date(d), getWidth() - Ui.ROW_X - 4), Ui.ROW_X, y, p);
        }
    }

    // ============================================================= extension points (Bold overrides)

    /** Always show the grid instead of the list views. */
    boolean gridAlways() { return false; }

    boolean inGrid() { return gridAlways() || menu.view() == Menu.GRID; }

    /** Draw an own idle screen; false = use {@link Clock}'s default. */
    boolean drawIdle(Canvas c, View v) { return false; }

    /** Add extra rows to the status menu. */
    void statusExtra(List<Ui.Item> rows) { }

    /** Handle a tap on an extra status row (true = handled). */
    boolean statusToggle(String k) { return false; }

    /** Read extra data on scan()'s background thread. */
    void scanExtra(Context c) { }
}
