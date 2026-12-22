package com.repunkt.bold;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Content and order of the main menu, configurable on the phone (long Punkt on an entry).
 *
 * Three views to try out:
 *  FAVOURITES  three fixed favourites on top (keys 1–3), below them the rest in your own order
 *  NUMBERS    all in your own order, the first nine with a digit
 *  USAGE   by frequency (the top three with a digit); frequency fades over time
 *  GRID       own presentation (Grid.java): pages with 3×2 apps, favourites first, then all the rest alphabetically
 *
 * The basis is the fixed list Launcher.APPS (own app before Punkt's). Added to that are other apps missing there
 * (e.g. Chat), and apps you explicitly add. All remaining apps live under "More apps".
 */
final class Menu {
    static final int FAVOURITES = 0, NUMBERS = 1, USAGE = 2, GRID = 3, VIEWS = 4;
    /** Package prefixes of our own apps: always offered in the menu, even when not in Launcher.APPS. */
    static final String[] OWN = {"com.repunkt."};
    /** Half-life of the frequency: 14 days. */
    static final double HALF_MS = 14 * 24 * 3600 * 1000.0;

    static final class Entry {
        final String pkg, name;
        final Intent intent;
        int digit; // 0 = none
        Entry(String pkg, String name, Intent intent) { this.pkg = pkg; this.name = name; this.intent = intent; }
    }

    final Context c;
    final SharedPreferences sp;

    Menu(Context c) { this.c = c; sp = c.getSharedPreferences("menue", Context.MODE_PRIVATE); }

    int view() { return Math.max(0, Math.min(VIEWS - 1, sp.getInt("ansicht", FAVOURITES))); }
    void view(int a) { sp.edit().putInt("ansicht", a).apply(); }

    List<String> list(String k) {
        String s = sp.getString(k, "");
        List<String> l = new ArrayList<>();
        for (String x : s.split("\n")) if (!x.isEmpty()) l.add(x);
        return l;
    }
    void list(String k, List<String> l) { sp.edit().putString(k, String.join("\n", l)).commit(); } // at once: Android Go likes to end the home screen

    /** Favourites on fixed slots 1–3 ("" = free). */
    String[] favourites() {
        String[] f = {"", "", ""};
        List<String> l = new ArrayList<>(Arrays.asList(sp.getString("favoriten", "").split("\n", -1)));
        for (int i = 0; i < 3 && i < l.size(); i++) f[i] = l.get(i);
        return f;
    }
    /** current: the favourites as they are shown right now (including the suggested ones, as long as nothing is chosen). */
    void favourite(int slot, String pkg, String[] current) {
        String[] f = sp.getBoolean("favoriten_gesetzt", false) ? favourites() : current.clone();
        for (int i = 0; i < 3; i++) if (f[i].equals(pkg)) f[i] = "";
        f[slot] = pkg;
        sp.edit().putString("favoriten", String.join("\n", f)).putBoolean("favoriten_gesetzt", true).commit(); // at once: Android Go likes to end the home screen
    }

    // ---------- frequency (phone only) ----------

    double value(String p, long now) {
        float w = sp.getFloat("w_" + p, 0);
        long t = sp.getLong("t_" + p, now);
        return w * Math.pow(0.5, (now - t) / HALF_MS);
    }
    void opened(String p) {
        long now = System.currentTimeMillis();
        sp.edit().putFloat("w_" + p, (float) (value(p, now) + 1)).putLong("t_" + p, now).apply();
    }

    // ---------- build ----------

    /** All launchable apps (package -> name), without Launcher itself and without Punkt's old launcher. */
    static boolean own(String p) { for (String o : OWN) if (p.startsWith(o)) return true; return false; }

    Map<String, String> launchable() {
        PackageManager pm = c.getPackageManager();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, String> m = new HashMap<>();
        for (ResolveInfo r : pm.queryIntentActivities(i, 0)) {
            String p = r.activityInfo.packageName;
            if (p.equals(c.getPackageName()) || p.equals("com.android.launcher3")) continue;
            m.put(p, String.valueOf(r.loadLabel(pm)));
        }
        return m;
    }

    /**
     * The menu entries in display order, with digits. base: entries from Launcher.APPS (already
     * resolved), known: all packages from Launcher.APPS (including the replaced ones).
     */
    List<Entry> entries(List<Entry> base, Set<String> known) { return arrange(order(base, known)); }

    /** The own order (without hidden ones), still without view and digits. */
    List<Entry> order(List<Entry> base, Set<String> known) {
        Map<String, String> all = launchable();
        Set<String> hidden = new HashSet<>(list("versteckt"));
        LinkedHashMap<String, Entry> m = new LinkedHashMap<>();
        for (Entry e : base) m.put(e.pkg, e);
        List<String> extra = new ArrayList<>();
        for (String p : all.keySet()) if (!known.contains(p) && own(p)) extra.add(p);
        extra.addAll(list("hinzu"));
        final Collator col = Collator.getInstance();
        Collections.sort(extra, (a, b) -> col.compare(String.valueOf(all.get(a)), String.valueOf(all.get(b))));
        PackageManager pm = c.getPackageManager();
        for (String p : extra) {
            if (m.containsKey(p) || !all.containsKey(p)) continue;
            Intent in = pm.getLaunchIntentForPackage(p);
            if (in != null) m.put(p, new Entry(p, all.get(p), in));
        }
        // own order: saved ones first, new ones at the back
        List<Entry> order = new ArrayList<>();
        for (String p : list("reihe")) { Entry e = m.remove(p); if (e != null) order.add(e); }
        order.addAll(m.values());
        order.removeIf(e -> hidden.contains(e.pkg));
        for (Entry e : order) e.digit = 0;
        return order;
    }

    /** Arranges by the chosen view and assigns the digits. */
    List<Entry> arrange(List<Entry> order) {
        List<Entry> out = new ArrayList<>();
        int a = view();
        if (a == USAGE) {
            final long now = System.currentTimeMillis();
            final List<Entry> ordList = new ArrayList<>(order);
            out.addAll(order);
            Collections.sort(out, (x, y) -> {
                int v = Double.compare(value(y.pkg, now), value(x.pkg, now));
                return v != 0 ? v : Integer.compare(ordList.indexOf(x), ordList.indexOf(y));
            });
            for (int i = 0; i < 3 && i < out.size(); i++) out.get(i).digit = i + 1;
        } else if (a == NUMBERS) {
            out.addAll(order);
            for (int i = 0; i < 9 && i < out.size(); i++) out.get(i).digit = i + 1;
        } else { // FAVOURITES and GRID
            String[] f = favouritesNow(order);
            for (int i = 0; i < 3; i++) {
                for (Entry e : order) if (e.pkg.equals(f[i])) { e.digit = i + 1; out.add(e); break; }
            }
            for (Entry e : order) if (e.digit == 0) out.add(e);
        }
        return out;
    }

    /** The favourites as they apply: chosen ones, otherwise (nothing chosen yet) the first three of the order. */
    String[] favouritesNow(List<Entry> order) {
        if (sp.getBoolean("favoriten_gesetzt", false)) return favourites();
        String[] f = {"", "", ""};
        for (int i = 0; i < 3 && i < order.size(); i++) f[i] = order.get(i).pkg;
        return f;
    }

    /** Favourites of the grid (star; order = order of the tiles on "Modular"). */
    List<String> gridFav(List<Entry> order) {
        if (sp.contains("raster_fav")) return list("raster_fav");
        List<String> l = new ArrayList<>();
        for (String f : favouritesNow(order)) if (!f.isEmpty()) l.add(f);
        return l;
    }
    void gridFavSet(List<String> l) { list("raster_fav", l); }

    /**
     * Grid with fixed slots (six per page, "" = empty): apps never move by themselves. Hidden or
     * removed apps leave a gap; new apps fill the first gap from page 2, otherwise appended at the back.
     * Fully empty pages drop out. The first time: favourites first, then all by name.
     */
    List<String> slots(List<Entry> order) {
        Set<String> present = new HashSet<>();
        for (Entry e : order) present.add(e.pkg);
        boolean fresh = !sp.contains("raster_plaetze");
        List<String> s = fresh ? new ArrayList<>() : new ArrayList<>(Arrays.asList(sp.getString("raster_plaetze", "").split("\n", -1)));
        if (s.size() == 1 && s.get(0).isEmpty()) s.clear();
        List<String> before = new ArrayList<>(s);
        for (int i = 0; i < s.size(); i++) if (!present.contains(s.get(i))) s.set(i, "");
        List<String> incoming = new ArrayList<>();
        if (fresh) for (String f : gridFav(order)) if (present.contains(f)) incoming.add(f);
        List<String> fav = new ArrayList<>(incoming);
        for (Entry e : gridList(order, fav.toArray(new String[0]))) incoming.add(e.pkg);
        for (String p : incoming) {
            if (s.contains(p)) continue;
            int free = -1;
            for (int i = fresh ? 0 : 6; i < s.size(); i++) if (s.get(i).isEmpty()) { free = i; break; }
            if (free >= 0) s.set(free, p); else s.add(p);
        }
        // drop fully empty pages and trailing empty slots
        for (int page = (s.size() - 1) / 6; page >= 0; page--) {
            boolean empty = true;
            for (int i = page * 6; i < Math.min(s.size(), page * 6 + 6); i++) if (!s.get(i).isEmpty()) empty = false;
            if (empty && s.size() > 0) for (int i = Math.min(s.size(), page * 6 + 6) - 1; i >= page * 6; i--) s.remove(i);
        }
        while (!s.isEmpty() && s.get(s.size() - 1).isEmpty()) s.remove(s.size() - 1);
        if (!s.equals(before) || fresh) slotsSet(s);
        return s;
    }
    void slotsSet(List<String> s) { sp.edit().putString("raster_plaetze", String.join("\n", s)).commit(); }

    /** List of the grid: all from the order except the favourites, by name (case-insensitive). */
    List<Entry> gridList(List<Entry> order, String[] fav) {
        Set<String> f = new HashSet<>(Arrays.asList(fav));
        List<Entry> l = new ArrayList<>();
        for (Entry e : order) if (!f.contains(e.pkg)) l.add(e);
        final Collator col = Collator.getInstance();
        col.setStrength(Collator.SECONDARY);
        Collections.sort(l, (a, b) -> col.compare(a.name, b.name));
        return l;
    }

    /** Apps for "More apps": launchable, but not in the menu (hidden ones included), by name. */
    List<Entry> more(List<Entry> inMenu) {
        Map<String, String> all = launchable();
        Set<String> inside = new HashSet<>();
        for (Entry e : inMenu) inside.add(e.pkg);
        PackageManager pm = c.getPackageManager();
        List<Entry> l = new ArrayList<>();
        for (Map.Entry<String, String> x : all.entrySet()) {
            if (inside.contains(x.getKey())) continue;
            Intent in = pm.getLaunchIntentForPackage(x.getKey());
            if (in != null) l.add(new Entry(x.getKey(), x.getValue(), in));
        }
        final Collator col = Collator.getInstance();
        Collections.sort(l, (a, b) -> col.compare(a.name, b.name));
        return l;
    }

    // ---------- change ----------

    /** Moves p in the own order by d (the current order of the menu counts). */
    void shift(List<Entry> now, String p, int d) {
        List<String> r = new ArrayList<>();
        for (Entry e : now) r.add(e.pkg);
        int i = r.indexOf(p), j = i + d;
        if (i < 0 || j < 0 || j >= r.size()) return;
        Collections.swap(r, i, j);
        list("reihe", r);
    }

    void hide(String p) {
        List<String> l = list("versteckt");
        if (!l.contains(p)) l.add(p);
        list("versteckt", l);
        String[] f = favourites();
        for (int i = 0; i < 3; i++) if (f[i].equals(p)) f[i] = "";
        sp.edit().putString("favoriten", String.join("\n", f)).apply();
        if (sp.contains("raster_fav")) { List<String> r = list("raster_fav"); r.remove(p); list("raster_fav", r); }
    }

    /** From "More apps" into the menu (shows hidden ones again). */
    void add(String p) {
        List<String> w = list("versteckt");
        w.remove(p);
        list("versteckt", w);
        List<String> h = list("hinzu");
        if (!h.contains(p)) h.add(p);
        list("hinzu", h);
    }
}
