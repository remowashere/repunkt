package com.repunkt.weather;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Which place the forecast is for.
 *
 * Two modes: "my location" (default) uses the phone's last known position, refreshed with a single
 * update when it is stale; "fixed" uses a place the user picked by name. Without any position at all
 * the forecast is for Amsterdam, NL.
 *
 * Place names: a fixed place keeps the name it was picked with. For "my location" the name comes
 * from Android's Geocoder if the phone has one, otherwise from OpenStreetMap's Nominatim (key-free),
 * looked up only when the position moved to another ~1 km cell; failing both, rounded coordinates.
 */
final class Where {

    static final double HOME_LAT = 52.3676, HOME_LON = 4.9041;
    static final String HOME_NAME = "Amsterdam";
    static final long STALE_MS = 30 * 60 * 1000L;   // older fixes are refreshed when the app opens

    static final class Spot {
        final double lat, lon;
        final String name;     // known name, or null
        Spot(double lat, double lon, String name) { this.lat = lat; this.lon = lon; this.name = name; }
    }

    private Where() { }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("place", Context.MODE_PRIVATE); }

    static boolean fixed(Context c) { return prefs(c).getBoolean("fixed", false); }
    static String fixedName(Context c) { return prefs(c).getString("fixedName", ""); }

    static void setFixed(Context c, Spot s) {
        prefs(c).edit().putBoolean("fixed", true).putString("fixedName", s.name)
            .putString("fixedLat", String.valueOf(s.lat)).putString("fixedLon", String.valueOf(s.lon)).apply();
    }

    static void setAuto(Context c) { prefs(c).edit().putBoolean("fixed", false).apply(); }

    static boolean mayLocate(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** The place to fetch for right now. */
    static Spot spot(Context c) {
        SharedPreferences p = prefs(c);
        if (p.getBoolean("fixed", false)) {
            return new Spot(Double.parseDouble(p.getString("fixedLat", "" + HOME_LAT)),
                            Double.parseDouble(p.getString("fixedLon", "" + HOME_LON)), p.getString("fixedName", HOME_NAME));
        }
        Location l = lastKnown(c);
        if (l != null) remember(c, l);
        if (!p.contains("lat")) return new Spot(HOME_LAT, HOME_LON, HOME_NAME);
        return new Spot(Double.parseDouble(p.getString("lat", "")), Double.parseDouble(p.getString("lon", "")), null);
    }

    /** Store a fix if it is newer than the one we have. */
    static void remember(Context c, Location l) {
        SharedPreferences p = prefs(c);
        if (l.getTime() <= p.getLong("fixAt", 0)) return;
        p.edit().putString("lat", String.valueOf(l.getLatitude())).putString("lon", String.valueOf(l.getLongitude()))
            .putLong("fixAt", l.getTime()).apply();
    }

    /** Whether the stored position is old (or missing) and worth a fresh fix. */
    static boolean stale(Context c) {
        return !fixed(c) && System.currentTimeMillis() - prefs(c).getLong("fixAt", 0) > STALE_MS;
    }

    /** Newest last-known location of any provider, or null. */
    @SuppressWarnings("MissingPermission")
    static Location lastKnown(Context c) {
        if (!mayLocate(c)) return null;
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        Location best = null;
        for (String prov : lm.getAllProviders()) {
            try {
                Location l = lm.getLastKnownLocation(prov);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            } catch (Exception ignored) { }
        }
        return best;
    }

    /**
     * Ask the network and GPS providers for one fresh fix, on the main thread. done runs once: with
     * true when a fix came in (and was stored), false after the timeout or when locating is not possible.
     */
    @SuppressWarnings("MissingPermission")
    static void locate(Context c, long timeoutMs, final Done done) {
        if (!mayLocate(c)) { done.run(false); return; }
        final LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        final Handler h = new Handler(Looper.getMainLooper());
        final Context app = c.getApplicationContext();
        final boolean[] over = {false};
        final LocationListener[] self = new LocationListener[1];
        final Runnable timeout = () -> {
            if (over[0]) return;
            over[0] = true;
            lm.removeUpdates(self[0]);
            done.run(false);
        };
        self[0] = new LocationListener() {
            @Override public void onLocationChanged(Location l) {
                if (over[0]) return;
                over[0] = true;
                h.removeCallbacks(timeout);
                lm.removeUpdates(this);
                remember(app, l);
                done.run(true);
            }
            @Override public void onStatusChanged(String s, int i, Bundle b) { }
            @Override public void onProviderEnabled(String s) { }
            @Override public void onProviderDisabled(String s) { }
        };
        boolean any = false;
        for (String prov : new String[]{LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER}) {
            try {
                if (lm.getProvider(prov) != null && lm.isProviderEnabled(prov)) {
                    lm.requestSingleUpdate(prov, self[0], Looper.getMainLooper());
                    any = true;
                }
            } catch (Exception ignored) { }
        }
        if (!any) { over[0] = true; done.run(false); return; }
        h.postDelayed(timeout, timeoutMs);
    }

    interface Done { void run(boolean gotFix); }

    // ---------- names ----------

    /** Display name for s: its own name, a reverse lookup (cached per ~1 km cell), or rounded coordinates. Network: call off the main thread. */
    static String name(Context c, Spot s) {
        if (s.name != null && !s.name.isEmpty()) return s.name;
        SharedPreferences p = prefs(c);
        String cell = String.format(Locale.US, "%.2f,%.2f", s.lat, s.lon);
        if (cell.equals(p.getString("nameCell", null))) return p.getString("nameOf", cell);
        String n = reverse(c, s.lat, s.lon);
        if (n == null) return String.format(Locale.US, "%.2f, %.2f", s.lat, s.lon); // try again next time
        p.edit().putString("nameCell", cell).putString("nameOf", n).apply();
        return n;
    }

    private static String reverse(Context c, double lat, double lon) {
        if (Geocoder.isPresent()) {
            try {
                List<Address> a = new Geocoder(c, Locale.ENGLISH).getFromLocation(lat, lon, 1);
                if (a != null && !a.isEmpty()) {
                    String n = a.get(0).getLocality();
                    if (n == null) n = a.get(0).getSubAdminArea();
                    if (n != null && !n.isEmpty()) return n;
                }
            } catch (Exception ignored) { }
        }
        try {
            String url = String.format(Locale.US,
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=10&lat=%.4f&lon=%.4f", lat, lon);
            JSONObject a = new JSONObject(Forecast.get(url)).optJSONObject("address");
            if (a != null) {
                for (String k : new String[]{"city", "town", "village", "municipality", "county"}) {
                    String n = a.optString(k, "");
                    if (!n.isEmpty()) return n;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** One search hit for a typed place name. */
    static final class Hit {
        final Spot spot;
        final String region;   // "Overijssel, The Netherlands"
        Hit(Spot spot, String region) { this.spot = spot; this.region = region; }
    }

    /** Search places by name with Open-Meteo's geocoding API (key-free). Network: call off the main thread. */
    static List<Hit> search(String q) throws Exception {
        String url = "https://geocoding-api.open-meteo.com/v1/search?count=10&language=en&format=json&name="
            + URLEncoder.encode(q.trim(), "UTF-8");
        JSONArray r = new JSONObject(Forecast.get(url)).optJSONArray("results");
        List<Hit> hits = new ArrayList<>();
        if (r == null) return hits;
        for (int i = 0; i < r.length(); i++) {
            JSONObject o = r.getJSONObject(i);
            StringBuilder region = new StringBuilder();
            for (String k : new String[]{"admin1", "country"}) {
                String v = o.optString(k, "");
                if (v.isEmpty()) continue;
                if (region.length() > 0) region.append(", ");
                region.append(v);
            }
            hits.add(new Hit(new Spot(o.getDouble("latitude"), o.getDouble("longitude"), o.getString("name")), region.toString()));
        }
        return hits;
    }
}
