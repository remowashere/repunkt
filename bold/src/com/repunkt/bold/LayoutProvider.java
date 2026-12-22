package com.repunkt.bold;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lets another repunkt app (Dock, the on-phone web server) read and change the launcher layout.
 * Protected by the signature permission com.repunkt.bold.permission.LAYOUT, so only apps signed
 * with our own key can use it.
 *
 *   call("get", null, null)  → Bundle "json": {
 *        view: 0..3 (favourites, numbered, usage, grid), views: [names],
 *        apps:  [{pkg, name, hidden}]  every launchable app the menu could show,
 *        order: [pkg]       menu order (hidden apps left out),
 *        favourites: [pkg, pkg, pkg]   slots 1–3, "" = empty,
 *        grid:  [pkg or ""] grid slots, six per page, "" = gap }
 *   call("set", json, null)  → Bundle "ok": true, or "error". Any subset of
 *        {view, order, hidden: [pkg], favourites, grid}; apps not listed in "hidden" become visible.
 *
 * Bold re-reads the layout every time it comes to the front.
 */
public class LayoutProvider extends ContentProvider {

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        try {
            Context c = getContext();
            Menu menu = new Menu(c);
            if ("get".equals(method)) out.putString("json", get(c, menu).toString());
            else if ("set".equals(method)) { set(menu, new JSONObject(arg)); out.putBoolean("ok", true); }
            else out.putString("error", "unknown method");
        } catch (Exception e) {
            out.putString("error", String.valueOf(e.getMessage()));
        }
        return out;
    }

    /** Launcher.APPS resolved the same way the launcher does it: first installed package per row. */
    static List<Menu.Entry> base(Context c, Set<String> known) {
        PackageManager pm = c.getPackageManager();
        String[] names = c.getResources().getStringArray(R.array.app_names);
        List<Menu.Entry> b = new ArrayList<>();
        known.add(c.getPackageName());
        for (int j = 0; j < Launcher.APPS.length; j++) {
            String[] row = Launcher.APPS[j];
            String hit = null;
            for (int i = 1; i < row.length; i++) {
                known.add(row[i]);
                if (hit != null) continue;
                try {
                    if (pm.getApplicationInfo(row[i], 0).enabled && pm.getLaunchIntentForPackage(row[i]) != null) hit = row[i];
                } catch (PackageManager.NameNotFoundException ignored) { }
            }
            if (hit != null) b.add(new Menu.Entry(hit, j < names.length ? names[j] : row[0], pm.getLaunchIntentForPackage(hit)));
        }
        return b;
    }

    private JSONObject get(Context c, Menu menu) throws Exception {
        Set<String> known = new HashSet<>();
        List<Menu.Entry> base = base(c, known);
        List<Menu.Entry> order = menu.order(base, known);
        Set<String> hidden = new HashSet<>(menu.list("versteckt"));

        JSONObject o = new JSONObject();
        o.put("view", menu.view());
        o.put("views", new JSONArray(Arrays.asList("Favourites", "Numbered", "By use", "Grid")));

        // every app that could be in the menu: the menu itself, then hidden ones and the rest ("More apps")
        JSONArray apps = new JSONArray();
        Set<String> listed = new HashSet<>();
        for (Menu.Entry e : order) { apps.put(app(e.pkg, e.name, false)); listed.add(e.pkg); }
        Map<String, String> all = menu.launchable();
        for (Menu.Entry e : base) if (!listed.contains(e.pkg)) { apps.put(app(e.pkg, e.name, true)); listed.add(e.pkg); }
        for (Map.Entry<String, String> x : all.entrySet())
            if (!listed.contains(x.getKey())) apps.put(app(x.getKey(), x.getValue(), true));
        o.put("apps", apps);

        JSONArray ord = new JSONArray();
        for (Menu.Entry e : order) ord.put(e.pkg);
        o.put("order", ord);
        o.put("favourites", new JSONArray(Arrays.asList(menu.favouritesNow(order))));
        o.put("grid", new JSONArray(menu.slots(order)));
        o.put("hiddenCount", hidden.size());
        return o;
    }

    private static JSONObject app(String pkg, String name, boolean hidden) throws Exception {
        return new JSONObject().put("pkg", pkg).put("name", name).put("hidden", hidden);
    }

    private void set(Menu menu, JSONObject j) throws Exception {
        if (j.has("view")) menu.view(Math.max(0, Math.min(Menu.VIEWS - 1, j.getInt("view"))));
        if (j.has("hidden")) {
            List<String> h = strings(j.getJSONArray("hidden"));
            menu.list("versteckt", h);
            // an app that is no longer hidden must show even if it is not in Launcher.APPS
            List<String> added = menu.list("hinzu");
            for (String p : strings(j.optJSONArray("order"))) if (!added.contains(p)) added.add(p);
            menu.list("hinzu", added);
        }
        if (j.has("order")) menu.list("reihe", strings(j.getJSONArray("order")));
        if (j.has("favourites")) {
            List<String> f = strings(j.getJSONArray("favourites"));
            while (f.size() < 3) f.add("");
            menu.sp.edit().putString("favoriten", String.join("\n", f.subList(0, 3)))
                .putBoolean("favoriten_gesetzt", true).commit();
        }
        if (j.has("grid")) menu.slotsSet(strings(j.getJSONArray("grid")));
    }

    private static List<String> strings(JSONArray a) throws Exception {
        List<String> l = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) l.add(a.getString(i));
        return l;
    }

    // Not a table provider: everything goes through call().
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
