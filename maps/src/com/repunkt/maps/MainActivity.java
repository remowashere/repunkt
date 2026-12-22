package com.repunkt.maps;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Maps: where am I, where is X, how far.
 *
 * Map: 2/8/4/6 move north/south/west/east, 1 or ▼ zoom out, 3 or ▲ zoom in, 5 back to me (and follow),
 * 0 to the target, # search, * saved places, Punkt menu, Back closes.
 * Menu, results and saved places are Ui.Rows lists; search and naming use a T9 text field.
 */
public class MainActivity extends Activity {
    static final int MAP = 0, MENU = 1, INPUT = 2, RESULTS = 3, SAVED = 4;
    static final int ASK_SEARCH = 0, ASK_NAME = 1;

    int mode = MAP, asking;
    MapView map;
    Ui.Rows rows;
    LinearLayout box;
    TextView title, status;
    Input input;
    Places places;
    LocationManager lm;
    boolean listening;
    List<Place> results = new ArrayList<>();
    Place toSave;                 // place waiting for a name
    int deleteArmed = -1;         // saved-place index that a second # deletes
    int searchRun;                // ignore answers of older searches
    final ExecutorService io = Executors.newSingleThreadExecutor();

    final LocationListener listener = new LocationListener() {
        @Override public void onLocationChanged(Location l) { if (better(l, map.me)) map.setMe(l); }
        @Override public void onStatusChanged(String s, int st, Bundle b) { }
        @Override public void onProviderEnabled(String s) { updateState(); }
        @Override public void onProviderDisabled(String s) { updateState(); }
    };

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        float k = Ui.scale(this);
        places = new Places(this);
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        map = new MapView(this);
        rows = new Ui.Rows(this);

        title = new TextView(this);
        title.setTextColor(Ui.FG);
        title.setTypeface(Ui.FONT);
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Ui.ROW_T * k);
        input = new Input(this, "");
        input.setHintTextColor(Ui.FAINT);
        input.setOnEditorActionListener((v, action, e) -> {
            if (action == EditorInfo.IME_ACTION_DONE) { submit(); return true; }
            return false;
        });
        status = new TextView(this);
        status.setTextColor(Ui.DIM);
        status.setTypeface(Ui.FONT);
        status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 16 * k);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (Ui.FOCUS_X * k + 4), (int) (24 * k), (int) (8 * k), 0);
        ViewGroup.LayoutParams wrap = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        box.addView(title, wrap);
        box.addView(input, new LinearLayout.LayoutParams(wrap));
        box.addView(status, new LinearLayout.LayoutParams(wrap));

        FrameLayout root = new FrameLayout(this);
        root.addView(map);
        root.addView(rows);
        root.addView(box);
        setContentView(root);

        restore();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 1);
        show(MAP);
        map.note(getString(R.string.hint_map));
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) { startLocation(); }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        box.setBackgroundColor(Ui.BG);
        startLocation();
        map.invalidate();
    }

    @Override protected void onPause() {
        super.onPause();
        stopLocation();       // GPS only while the map is on screen
        persist();
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        map.tiles.shutdown();
        super.onDestroy();
    }

    // ---------- location ----------

    void startLocation() {
        if (listening) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            map.state = getString(R.string.no_permission);
            map.invalidate();
            return;
        }
        List<String> all = lm.getAllProviders();
        for (String prov : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            if (!all.contains(prov)) continue;   // Android Go may ship without a network-location provider
            try {
                lm.requestLocationUpdates(prov, 2000, 0, listener);
                listening = true;
                Location last = lm.getLastKnownLocation(prov);
                if (last != null && better(last, map.me)) map.setMe(last);
            } catch (SecurityException | IllegalArgumentException ignored) { }
        }
        updateState();
    }

    void stopLocation() {
        if (!listening) return;
        try { lm.removeUpdates(listener); } catch (SecurityException ignored) { }
        listening = false;
    }

    void updateState() {
        boolean on = false;
        for (String prov : lm.getProviders(true))
            if (prov.equals(LocationManager.GPS_PROVIDER) || prov.equals(LocationManager.NETWORK_PROVIDER)) on = true;
        map.state = getString(on ? R.string.waiting_fix : R.string.location_off);
        map.invalidate();
    }

    /** Take l over the current fix when it is the first, clearly newer, at least as precise, or from the same source. */
    static boolean better(Location l, Location cur) {
        if (cur == null) return true;
        if (l.getTime() - cur.getTime() > 20000) return true;
        if (l.getProvider() != null && l.getProvider().equals(cur.getProvider())) return l.getTime() >= cur.getTime();
        return l.getAccuracy() <= cur.getAccuracy();
    }

    // ---------- saved state ----------

    SharedPreferences prefs() { return getSharedPreferences("map", MODE_PRIVATE); }

    void restore() {
        SharedPreferences s = prefs();
        if (s.contains("lat")) {
            map.centre(Double.longBitsToDouble(s.getLong("lat", 0)), Double.longBitsToDouble(s.getLong("lon", 0)));
            map.z = s.getInt("z", map.z);
            map.follow = s.getBoolean("follow", false);
        } else {
            map.follow = true;   // first start: go to me as soon as there is a fix
        }
        if (s.contains("tlat"))
            map.target = new Place(s.getString("tname", ""), null,
                    Double.longBitsToDouble(s.getLong("tlat", 0)), Double.longBitsToDouble(s.getLong("tlon", 0)));
    }

    void persist() {
        SharedPreferences.Editor e = prefs().edit()
                .putLong("lat", Double.doubleToLongBits(map.lat)).putLong("lon", Double.doubleToLongBits(map.lon))
                .putInt("z", map.z).putBoolean("follow", map.follow);
        if (map.target != null)
            e.putString("tname", map.target.name)
             .putLong("tlat", Double.doubleToLongBits(map.target.lat)).putLong("tlon", Double.doubleToLongBits(map.target.lon));
        else e.remove("tname").remove("tlat").remove("tlon");
        e.apply();
    }

    // ---------- screens ----------

    void show(int m) {
        mode = m;
        deleteArmed = -1;
        map.setVisibility(View.VISIBLE);             // stays underneath, so Back is instant
        rows.setVisibility(m == MENU || m == RESULTS || m == SAVED ? View.VISIBLE : View.GONE);
        box.setVisibility(m == INPUT ? View.VISIBLE : View.GONE);
        // Outside the text field the keyboard must not stay attached to it, or it eats * and # (see chat/).
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        boolean typing = m == INPUT;
        input.setFocusable(typing);
        input.setFocusableInTouchMode(typing);
        if (typing) {
            input.requestFocus();
            input.setSelection(input.getText().length());
            imm.restartInput(input);
            input.showKeyboard();
        } else {
            input.hideKeyboard();
            View f = m == MAP ? map : rows;
            f.requestFocus();
            imm.restartInput(f);
        }
        if (m == MENU) menu();
        else if (m == RESULTS) listResults();
        else if (m == SAVED) listSaved(0);
    }

    void menu() {
        List<Ui.Item> r = new ArrayList<>();
        r.add(new Ui.Item(getString(R.string.search), null, "search"));
        r.add(new Ui.Item(getString(R.string.my_location), map.me == null ? (map.state.isEmpty() ? getString(R.string.no_fix) : map.state) : null, "me"));
        r.add(new Ui.Item(getString(R.string.saved), places.list.isEmpty() ? null : String.valueOf(places.list.size()), "saved"));
        r.add(new Ui.Item(getString(R.string.save_here), null, "save"));
        if (map.target != null) {
            r.add(new Ui.Item(getString(R.string.go_target), map.target.name, "target"));
            r.add(new Ui.Item(getString(R.string.clear_target), map.target.name, "clear"));
        }
        r.add(new Ui.Item(getString(R.string.share), null, "share"));
        rows.hint = "";
        rows.set(r, 0);
    }

    void listResults() {
        List<Ui.Item> r = new ArrayList<>();
        for (Place p : results) r.add(item(p));
        rows.hint = getString(R.string.hint_results);
        rows.set(r, 0);
    }

    void listSaved(int select) {
        List<Ui.Item> r = new ArrayList<>();
        for (Place p : places.list) r.add(item(p));
        if (r.isEmpty()) r.add(new Ui.Item(getString(R.string.none_saved), getString(R.string.none_saved_sub), null));
        rows.hint = places.list.isEmpty() ? "" : getString(R.string.hint_saved);
        rows.set(r, select);
    }

    /** A place as a list row: name, address below, distance from me on the right. */
    Ui.Item item(Place p) {
        Ui.Item it = new Ui.Item(p.name, p.sub, p);
        if (map.me != null)
            it.right = Geo.formatDistance(Geo.distance(map.me.getLatitude(), map.me.getLongitude(), p.lat, p.lon)[0]);
        return it;
    }

    void ask(int what, String prefill) {
        asking = what;
        title.setText(what == ASK_SEARCH ? R.string.search : R.string.name_place);
        input.setHint(what == ASK_SEARCH ? R.string.hint_search : R.string.hint_name);
        input.setText(prefill);
        status.setText(R.string.hint_input);
        show(INPUT);
    }

    // ---------- actions ----------

    void choose() {
        Ui.Item it = rows.current();
        if (it == null) return;
        if (mode == MENU) {
            String t = (String) it.tag;
            switch (t) {
                case "search": ask(ASK_SEARCH, lastQuery); break;
                case "me": show(MAP); toMe(); break;
                case "saved": show(SAVED); break;
                case "save": {
                    toSave = placeHere();
                    ask(ASK_NAME, toSave.name);
                    break;
                }
                case "target": show(MAP); toTarget(); break;
                case "clear": map.target = null; show(MAP); map.note(getString(R.string.target_cleared)); break;
                case "share": show(MAP); share(); break;
            }
        } else if ((mode == RESULTS || mode == SAVED) && it.tag instanceof Place) {
            go((Place) it.tag);
        }
    }

    /** Make p the target and show it: fit its area if known, else street level. */
    void go(Place p) {
        map.target = new Place(p.name, p.sub, p.lat, p.lon);
        map.follow = false;
        show(MAP);
        int z = 16;
        if (p.box != null)
            z = Geo.fitZoom(p.box[0], p.box[1], p.box[2], p.box[3], map.getWidth(), map.getHeight(), 4, 17);
        map.z = z;
        map.centre(p.lat, p.lon);
    }

    void toMe() {
        map.follow = true;
        if (map.me == null) { map.note(map.info()); map.invalidate(); return; }
        if (map.z < 14) map.z = 16;
        map.centre(map.me.getLatitude(), map.me.getLongitude());
    }

    void toTarget() {
        if (map.target == null) { map.note(getString(R.string.no_target)); return; }
        map.follow = false;
        map.centre(map.target.lat, map.target.lon);
    }

    /** The place "Save this place" means: the target if set, else me while following, else the map centre. */
    Place placeHere() {
        if (map.target != null) return map.target;
        if (map.follow && map.me != null)
            return new Place("", Geo.coords(map.me.getLatitude(), map.me.getLongitude()), map.me.getLatitude(), map.me.getLongitude());
        return new Place("", Geo.coords(map.lat, map.lon), map.lat, map.lon);
    }

    void share() {
        Place p = placeHere();
        String text = Geo.coords(p.lat, p.lon) + "\n" + String.format(Locale.US,
                "https://www.openstreetmap.org/?mlat=%.5f&mlon=%.5f#map=%d/%.5f/%.5f", p.lat, p.lon, Math.max(map.z, 15), p.lat, p.lon);
        if (p.name != null && !p.name.isEmpty()) text = p.name + "\n" + text;
        ClipboardManager cb = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cb != null) cb.setPrimaryClip(ClipData.newPlainText("coordinates", text));
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(send, getString(R.string.share_with)));
        } catch (Exception e) {
            map.note(getString(R.string.copied));
        }
    }

    String lastQuery = "";

    /** Punkt in the text field: search, or store the place under the typed name. */
    void submit() {
        String s = input.getText().toString().trim();
        if (asking == ASK_NAME) {
            Place p = toSave;
            if (p == null) { show(MAP); return; }
            String name = s.isEmpty() ? (p.sub != null ? p.sub : getString(R.string.unnamed)) : s;
            places.add(new Place(name, Geo.coords(p.lat, p.lon), p.lat, p.lon));
            toSave = null;
            show(MAP);
            map.note(getString(R.string.saved_ok));
            return;
        }
        if (s.isEmpty()) return;
        lastQuery = s;
        status.setText(R.string.searching);
        final int run = ++searchRun;
        // Bias towards what is on screen, at least about ±0.5° so a city view still finds nearby towns.
        double[] v = viewbox();
        try {
            io.execute(() -> {
                List<Place> found = null;
                try { found = Nominatim.search(s, v[0], v[1], v[2], v[3]); } catch (Exception ignored) { }
                final List<Place> f = found;
                runOnUiThread(() -> {
                    if (run != searchRun || mode != INPUT) return;
                    if (f == null) { status.setText(R.string.no_connection); return; }
                    if (f.isEmpty()) { status.setText(R.string.no_results); return; }
                    results = f;
                    show(RESULTS);
                });
            });
        } catch (Exception ignored) { } // after onDestroy
    }

    /** {west, north, east, south} of the screen, widened to at least ±0.5°. */
    double[] viewbox() {
        int z = map.z, w = Math.max(1, map.getWidth()), h = Math.max(1, map.getHeight());
        double cx = Geo.lonToX(map.lon, z), cy = Geo.latToY(map.lat, z);
        double west = Geo.xToLon(cx - w / 2.0, z), east = Geo.xToLon(cx + w / 2.0, z);
        double north = Geo.yToLat(cy - h / 2.0, z), south = Geo.yToLat(cy + h / 2.0, z);
        if (east < west || east - west < 1) { west = map.lon - 0.5; east = map.lon + 0.5; }
        if (north - south < 1) { north = Geo.clampLat(map.lat + 0.5); south = Geo.clampLat(map.lat - 0.5); }
        return new double[]{Math.max(-180, west), north, Math.min(180, east), south};
    }

    // ---------- keys ----------

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (mode == INPUT && e.getAction() == KeyEvent.ACTION_DOWN) {
            int c = e.getKeyCode();
            if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { submit(); return true; }
            // Back deletes a character (the field's own behaviour); with an empty field it leaves.
            if (c == KeyEvent.KEYCODE_BACK && input.getText().length() == 0) {
                searchRun++;
                show(asking == ASK_SEARCH ? MAP : MENU);
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        if (mode == MAP) return mapKey(c, e) || super.onKeyDown(c, e);
        if (mode == INPUT) return super.onKeyDown(c, e);
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: rows.move(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: rows.move(1); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: choose(); return true;
            case KeyEvent.KEYCODE_POUND:
                if (mode == SAVED && !places.list.isEmpty()) {
                    int i = rows.selected();
                    if (deleteArmed == i) {
                        places.remove(i);
                        deleteArmed = -1;
                        listSaved(Math.min(i, places.list.size() - 1));
                        rows.status(getString(R.string.deleted));
                    } else {
                        deleteArmed = i;
                        rows.status(getString(R.string.delete_again));
                    }
                }
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (mode == RESULTS) ask(ASK_SEARCH, lastQuery);
                else show(MAP);
                return true;
        }
        return super.onKeyDown(c, e);
    }

    boolean mapKey(int c, KeyEvent e) {
        boolean first = e.getRepeatCount() == 0;
        switch (c) {
            case KeyEvent.KEYCODE_2: map.pan(0, -0.4f); return true;
            case KeyEvent.KEYCODE_8: map.pan(0, 0.4f); return true;
            case KeyEvent.KEYCODE_4: map.pan(-0.4f, 0); return true;
            case KeyEvent.KEYCODE_6: map.pan(0.4f, 0); return true;
            case KeyEvent.KEYCODE_1: case KeyEvent.KEYCODE_DPAD_DOWN: if (first) map.zoom(-1); return true;
            case KeyEvent.KEYCODE_3: case KeyEvent.KEYCODE_DPAD_UP: if (first) map.zoom(1); return true;
            case KeyEvent.KEYCODE_5: toMe(); return true;
            case KeyEvent.KEYCODE_0: toTarget(); return true;
            case KeyEvent.KEYCODE_POUND: ask(ASK_SEARCH, lastQuery); return true;
            case KeyEvent.KEYCODE_STAR: show(SAVED); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: show(MENU); return true;
        }
        return false;
    }
}
