package com.repunkt.dock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * /sdcard/MP02/radio.txt, the station list the Music app reads: one "Name | URL" per line,
 * lines starting with # are comments. Comments and other non-station lines are kept on save
 * (at the top, in their original order).
 */
final class Radio {
    private Radio() { }

    static final int MAX = 300;

    static File file() { return new File(new File(Store.sd(), "MP02"), "radio.txt"); }

    static JSONObject read() throws IOException, JSONException {
        File f = file();
        JSONArray st = new JSONArray();
        int other = 0;
        if (f.exists()) {
            for (String line : lines(f)) {
                String t = line.trim();
                int bar = t.indexOf('|');
                if (t.startsWith("#") || bar < 1) { if (!t.isEmpty()) other++; continue; }
                st.put(new JSONObject().put("name", t.substring(0, bar).trim()).put("url", t.substring(bar + 1).trim()));
            }
        }
        return new JSONObject().put("exists", f.exists()).put("stations", st).put("comments", other);
    }

    static void write(JSONArray stations) throws IOException, JSONException, Http.Fail {
        if (stations.length() > MAX) throw new Http.Fail(400, "Too many stations");
        StringBuilder sb = new StringBuilder();
        File f = file();
        if (f.exists()) {
            for (String line : lines(f)) {
                String t = line.trim();
                if (t.startsWith("#") || (t.indexOf('|') < 1 && !t.isEmpty())) sb.append(line).append('\n');
            }
        } else {
            sb.append("# One station per line: Name | stream URL\n");
        }
        for (int i = 0; i < stations.length(); i++) {
            JSONObject s = stations.getJSONObject(i);
            String name = s.optString("name").trim(), url = s.optString("url").trim();
            if (name.isEmpty()) throw new Http.Fail(400, "Station " + (i + 1) + " has no name");
            if (name.startsWith("#") || bad(name) || name.length() > 120) throw new Http.Fail(400, "Bad name: " + name);
            if (!(url.startsWith("http://") || url.startsWith("https://")) || bad(url) || url.indexOf(' ') >= 0 || url.length() > 1000)
                throw new Http.Fail(400, "Bad URL for " + name);
            sb.append(name).append(" | ").append(url).append('\n');
        }
        File dir = f.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Http.Fail(500, "Cannot create MP02 folder");
        File tmp = new File(dir, ".radio.txt.tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        }
        if (!tmp.renameTo(f)) { tmp.delete(); throw new Http.Fail(500, "Cannot replace radio.txt"); }
    }

    private static boolean bad(String s) {
        for (int i = 0; i < s.length(); i++) { char c = s.charAt(i); if (c < 0x20 || c == '|') return true; }
        return false;
    }

    private static List<String> lines(File f) throws IOException {
        List<String> r = new ArrayList<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            for (String l; (l = in.readLine()) != null; ) r.add(l);
        }
        return r;
    }
}
