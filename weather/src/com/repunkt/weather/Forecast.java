package com.repunkt.weather;

import android.content.Context;
import com.repunkt.ui.Files;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One weather forecast from Open-Meteo (no key needed), plus everything around it:
 * fetching, a private cache for instant display, and the shared file for the launcher.
 *
 * The launcher contract, /sdcard/MP02/weather.txt (UTF-8, key=value per line, written atomically):
 *   time=&lt;epoch ms of fetch&gt;
 *   place=&lt;place name&gt;
 *   now=&lt;rounded temp&gt;°, &lt;short description&gt;
 *   now.code=&lt;WMO weather code&gt;
 *   day.YYYY-MM-DD=&lt;description&gt;|&lt;min&gt;°|&lt;max&gt;°|&lt;rain probability, number only, empty if unknown&gt;
 */
final class Forecast {

    static final String API = "https://api.open-meteo.com/v1/forecast";
    static final String SHARED = "MP02/weather.txt";
    static final String CACHE = "last.json";
    static final int TIMEOUT_MS = 15000;

    static final class Day {
        String date;       // YYYY-MM-DD, local to the place
        int code, min, max;
        int rain = -1;     // max precipitation probability in %, -1 = unknown
    }

    long time;             // when it was fetched (epoch ms)
    String place;
    int nowTemp, nowCode;
    final List<Day> days = new ArrayList<>();

    // ---------- fetching ----------

    /** Result of the last update(): whether the shared file could be written. */
    static volatile boolean sharedOk = true;

    /**
     * Fetch the forecast for the current place, store it privately and in the shared file.
     * Runs on a background thread; one update at a time (the job and the app may overlap).
     */
    static synchronized Forecast update(Context c) throws Exception {
        Where.Spot s = Where.spot(c);
        String name = Where.name(c, s); // may do a (cached) reverse lookup over the network
        String url = String.format(Locale.US,
            "%s?latitude=%.4f&longitude=%.4f&current=temperature_2m,weather_code"
            + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max"
            + "&timezone=auto&forecast_days=7", API, s.lat, s.lon);
        JSONObject data = new JSONObject(get(url));
        Forecast f = parse(data);
        f.time = System.currentTimeMillis();
        f.place = name;

        JSONObject cache = new JSONObject();
        cache.put("time", f.time);
        cache.put("place", f.place);
        cache.put("data", data);
        Files.writeText(new File(c.getFilesDir(), CACHE), cache.toString());
        sharedOk = f.writeShared();
        return f;
    }

    /** The last stored forecast, or null. */
    static Forecast cached(Context c) {
        try {
            JSONObject o = new JSONObject(Files.readText(new File(c.getFilesDir(), CACHE)));
            Forecast f = parse(o.getJSONObject("data"));
            f.time = o.getLong("time");
            f.place = o.optString("place", "");
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    static Forecast parse(JSONObject o) throws Exception {
        Forecast f = new Forecast();
        JSONObject cur = o.getJSONObject("current");
        f.nowTemp = (int) Math.round(cur.getDouble("temperature_2m"));
        f.nowCode = cur.getInt("weather_code");
        JSONObject d = o.getJSONObject("daily");
        JSONArray t = d.getJSONArray("time"), code = d.getJSONArray("weather_code"),
            hi = d.getJSONArray("temperature_2m_max"), lo = d.getJSONArray("temperature_2m_min");
        JSONArray rain = d.optJSONArray("precipitation_probability_max");
        for (int i = 0; i < t.length(); i++) {
            if (code.isNull(i) || hi.isNull(i) || lo.isNull(i)) continue;
            Day day = new Day();
            day.date = t.getString(i);
            day.code = code.getInt(i);
            day.max = (int) Math.round(hi.getDouble(i));
            day.min = (int) Math.round(lo.getDouble(i));
            if (rain != null && !rain.isNull(i)) day.rain = rain.getInt(i);
            f.days.add(day);
        }
        return f;
    }

    /** Write MP02/weather.txt via a .tmp file and a rename, so the launcher never reads half a file. */
    boolean writeShared() {
        StringBuilder b = new StringBuilder();
        b.append("time=").append(time).append('\n');
        b.append("place=").append(place.replace('\n', ' ')).append('\n');
        b.append("now=").append(nowTemp).append("°, ").append(describe(nowCode)).append('\n');
        b.append("now.code=").append(nowCode).append('\n');
        for (Day d : days) {
            b.append("day.").append(d.date).append('=').append(describe(d.code))
             .append('|').append(d.min).append("°|").append(d.max).append("°|")
             .append(d.rain >= 0 ? String.valueOf(d.rain) : "").append('\n');
        }
        File f = Files.inStorage(SHARED);
        File tmp = new File(f.getPath() + ".tmp");
        if (!Files.writeText(tmp, b.toString())) return false;
        if (tmp.renameTo(f)) return true;
        tmp.delete();
        return false;
    }

    // ---------- network ----------

    static final String AGENT = "repunkt-weather/1.0 (+https://github.com/remowashere/repunkt)";

    /** Plain HTTP GET returning the body as UTF-8; throws on anything but 200. */
    static String get(String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        try {
            h.setConnectTimeout(TIMEOUT_MS);
            h.setReadTimeout(TIMEOUT_MS);
            h.setRequestProperty("User-Agent", AGENT);
            h.setRequestProperty("Accept-Language", "en");
            int code = h.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            try (InputStream in = h.getInputStream()) {
                return new String(Files.readAll(in), "UTF-8");
            }
        } finally {
            h.disconnect();
        }
    }

    // ---------- WMO weather codes ----------

    /** Short English description of a WMO weather code (as used by Open-Meteo). */
    static String describe(int code) {
        switch (code) {
            case 0: return "clear";
            case 1: return "mostly clear";
            case 2: return "partly cloudy";
            case 3: return "overcast";
            case 45: case 48: return "fog";
            case 51: return "light drizzle";
            case 53: return "drizzle";
            case 55: return "heavy drizzle";
            case 56: case 57: return "freezing drizzle";
            case 61: return "light rain";
            case 63: return "rain";
            case 65: return "heavy rain";
            case 66: case 67: return "freezing rain";
            case 71: return "light snow";
            case 73: return "snow";
            case 75: return "heavy snow";
            case 77: return "snow grains";
            case 80: return "light showers";
            case 81: return "showers";
            case 82: return "heavy showers";
            case 85: case 86: return "snow showers";
            case 95: return "thunderstorm";
            case 96: case 99: return "thunderstorm, hail";
            default: return "unknown";
        }
    }

    static String capital(String s) {
        return s == null || s.isEmpty() ? "" : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
