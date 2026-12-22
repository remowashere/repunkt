package com.repunkt.maps;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Place search with OpenStreetMap's Nominatim. Follows its usage policy: an identifying User-Agent,
 * at most one request per second (enforced here), and only on an explicit search (no search-as-you-type).
 * Call from a background thread.
 */
final class Nominatim {
    private static final String URL_BASE = "https://nominatim.openstreetmap.org/search";
    private static long last;      // time of the previous request (ms, monotonic)

    private Nominatim() { }

    /** Search q, preferring results inside the box west/north/east/south (not limited to it). */
    static List<Place> search(String q, double west, double north, double east, double south) throws Exception {
        synchronized (Nominatim.class) {
            long wait = last + 1100 - android.os.SystemClock.elapsedRealtime();
            if (wait > 0) Thread.sleep(wait);
            last = android.os.SystemClock.elapsedRealtime();
        }
        String url = URL_BASE + "?format=json&limit=8&addressdetails=0"
                + "&q=" + URLEncoder.encode(q, "UTF-8")
                + String.format(Locale.US, "&viewbox=%.5f,%.5f,%.5f,%.5f", west, north, east, south)
                + "&accept-language=" + URLEncoder.encode(Locale.getDefault().getLanguage(), "UTF-8");
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        try {
            http.setConnectTimeout(10000);
            http.setReadTimeout(15000);
            http.setRequestProperty("User-Agent", Tiles.USER_AGENT);
            int code = http.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (InputStream in = http.getInputStream()) {
                byte[] b = new byte[8192];
                for (int n; (n = in.read(b)) > 0; ) buf.write(b, 0, n);
            }
            JSONArray a = new JSONArray(buf.toString("UTF-8"));
            List<Place> r = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                String full = o.optString("display_name", "");
                int comma = full.indexOf(',');
                String name = comma > 0 ? full.substring(0, comma).trim() : full;
                String sub = comma > 0 ? full.substring(comma + 1).trim() : null;
                Place p = new Place(name, sub, Double.parseDouble(o.getString("lat")), Double.parseDouble(o.getString("lon")));
                JSONArray bb = o.optJSONArray("boundingbox");     // [south, north, west, east] as strings
                if (bb != null && bb.length() == 4)
                    p.box = new double[]{bb.getDouble(0), bb.getDouble(1), bb.getDouble(2), bb.getDouble(3)};
                r.add(p);
            }
            return r;
        } finally {
            http.disconnect();
        }
    }
}
