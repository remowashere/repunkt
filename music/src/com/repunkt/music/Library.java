package com.repunkt.music;

import android.os.Environment;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * What there is to play, read straight from shared storage (no media database):
 *   Music/       any folder tree; a folder is shown as it is on disk (album, then CD1..CDn, then tracks)
 *   Audiobooks/  one entry per file or folder; a folder's files are its parts, in name order
 *   MP02/radio.txt  one "Name | URL" line per station
 */
final class Library {
    static final File ROOT = Environment.getExternalStorageDirectory();
    static final File MUSIC = new File(ROOT, "Music");
    static final File BOOKS = new File(ROOT, "Audiobooks");
    static final File STATIONS = new File(new File(ROOT, "MP02"), "radio.txt");

    static final int KIND_MUSIC = 0, KIND_BOOK = 1, KIND_RADIO = 2;

    private static final String[] AUDIO = {"mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "flac", "wav"};

    /** Something to play: an ordered list of sources plus how to treat them. */
    static final class Queue {
        int kind;
        String key, title;
        String[] paths, names;
        boolean book() { return kind == KIND_BOOK; }
        boolean live() { return kind == KIND_RADIO; }
    }

    /** A folder under Music/, with its sub-folders and tracks (only branches that hold audio). */
    static final class Folder {
        File dir;
        String name;
        final List<Folder> folders = new ArrayList<>();
        final List<File> tracks = new ArrayList<>();
        int total; // tracks in this folder and everything below it
    }

    static boolean isAudio(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || name.startsWith(".")) return false;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        for (String a : AUDIO) if (a.equals(ext)) return true;
        return false;
    }

    /**
     * Order names the way people number things: "CD2" before "CD10", "9. x" before "10. x".
     * Runs of digits compare by value, everything else case-insensitively.
     */
    static final Comparator<String> BY_NAME = (a, b) -> {
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i), cb = b.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int ei = i, ej = j;
                while (ei < a.length() && Character.isDigit(a.charAt(ei))) ei++;
                while (ej < b.length() && Character.isDigit(b.charAt(ej))) ej++;
                String na = strip0(a.substring(i, ei)), nb = strip0(b.substring(j, ej));
                int c = na.length() != nb.length() ? na.length() - nb.length() : na.compareTo(nb);
                if (c != 0) return c;
                i = ei; j = ej;
            } else {
                int c = Character.compare(Character.toLowerCase(ca), Character.toLowerCase(cb));
                if (c != 0) return c;
                i++; j++;
            }
        }
        return (a.length() - i) - (b.length() - j);
    };

    private static String strip0(String s) {
        int k = 0;
        while (k < s.length() - 1 && s.charAt(k) == '0') k++;
        return s.substring(k);
    }

    private static File[] sorted(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null) return new File[0];
        Arrays.sort(fs, (x, y) -> BY_NAME.compare(x.getName(), y.getName()));
        return fs;
    }

    /** "VA - The Ultimate Collection Car Hits" → "The Ultimate Collection Car Hits". */
    static String folderName(String n) {
        String s = n.replaceFirst("^(?i)(VA|Various Artists)\\s*[-–]\\s*", "").trim();
        return s.isEmpty() ? n : s;
    }

    /** "03. Madness - Our House.mp3" → "Madness - Our House". */
    static String trackName(String n) {
        int dot = n.lastIndexOf('.');
        String s = dot > 0 ? n.substring(0, dot) : n;
        // "03. x", "03 - x", "3) x", "03_x", "03 x" — but keep "99 Luftballons"
        String t = s.replaceFirst("^(\\d{1,3}\\s*[.)_-]+\\s*|0\\d\\s+)", "").trim();
        return t.isEmpty() ? s : t;
    }

    /** "Cher - If I Could Turn Back Time" → {"If I Could Turn Back Time", "Cher"}; no " - " → {name, null}. */
    static String[] songAndArtist(String name) {
        int d = name.indexOf(" - ");
        if (d < 1 || d + 3 >= name.length()) return new String[]{name, null};
        return new String[]{name.substring(d + 3).trim(), name.substring(0, d).trim()};
    }

    /** Length of the whole-word prefix all these folder names share (0 if fewer than two, or nothing left). */
    static int commonPrefix(List<Folder> fs) {
        if (fs.size() < 2) return 0;
        String a = fs.get(0).name;
        int n = a.length();
        for (Folder f : fs) {
            int i = 0;
            while (i < n && i < f.name.length() && Character.toLowerCase(a.charAt(i)) == Character.toLowerCase(f.name.charAt(i))) i++;
            n = i;
        }
        while (n > 0 && a.charAt(n - 1) != ' ') n--; // back to a word boundary
        for (Folder f : fs) if (f.name.substring(n).trim().isEmpty()) return 0;
        return n;
    }

    // ---------- Music ----------

    static Folder scan(File dir) {
        Folder f = new Folder();
        f.dir = dir;
        f.name = folderName(dir.getName());
        for (File c : sorted(dir)) {
            if (c.isDirectory()) {
                Folder sub = scan(c);
                if (sub.total > 0) { f.folders.add(sub); f.total += sub.total; }
            } else if (isAudio(c.getName())) {
                f.tracks.add(c);
                f.total++;
            }
        }
        return f;
    }

    static Folder music() {
        MUSIC.mkdirs();
        return scan(MUSIC);
    }

    private static void collect(Folder f, List<File> out) {
        for (Folder sub : f.folders) collect(sub, out);
        out.addAll(f.tracks);
    }

    /** Everything in and below a folder, in order. Sub-folders first (CD1, CD2, ...), loose tracks last. */
    static Queue queue(Folder f) {
        List<File> all = new ArrayList<>();
        collect(f, all);
        Queue q = new Queue();
        q.kind = KIND_MUSIC;
        q.key = "music:" + f.dir.getAbsolutePath();
        q.title = f.dir.equals(MUSIC) ? null : f.name;
        q.paths = new String[all.size()];
        q.names = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            q.paths[i] = all.get(i).getAbsolutePath();
            q.names[i] = trackName(all.get(i).getName());
        }
        return q;
    }

    /** Album name for display under a playing track: "Power Ballads · CD2" (relative to Music/). */
    static String where(String path) {
        File d = new File(path).getParentFile();
        List<String> parts = new ArrayList<>();
        while (d != null && !d.equals(MUSIC) && !d.equals(BOOKS) && !d.equals(ROOT)) {
            parts.add(0, folderName(d.getName()));
            d = d.getParentFile();
        }
        StringBuilder b = new StringBuilder();
        for (String p : parts) { if (b.length() > 0) b.append(" · "); b.append(p); }
        return b.toString();
    }

    // ---------- Audiobooks ----------

    static List<Queue> books() {
        BOOKS.mkdirs();
        List<Queue> r = new ArrayList<>();
        for (File f : sorted(BOOKS)) {
            List<File> parts = new ArrayList<>();
            if (f.isDirectory()) { Folder s = scan(f); collect(s, parts); }
            else if (isAudio(f.getName())) parts.add(f);
            if (parts.isEmpty()) continue;
            Queue q = new Queue();
            q.kind = KIND_BOOK;
            q.key = "book:" + f.getName();
            q.title = f.isDirectory() ? f.getName() : trackName(f.getName());
            q.paths = new String[parts.size()];
            q.names = new String[parts.size()];
            for (int i = 0; i < parts.size(); i++) {
                q.paths[i] = parts.get(i).getAbsolutePath();
                q.names[i] = trackName(parts.get(i).getName());
            }
            r.add(q);
        }
        return r;
    }

    // ---------- Radio ----------

    private static final String STATIONS_DEFAULT =
        "# One station per line: Name | stream URL\n"
        + "NPO Radio 1 | https://icecast.omroep.nl/radio1-bb-mp3\n"
        + "NPO Radio 2 | https://icecast.omroep.nl/radio2-bb-mp3\n"
        + "NPO 3FM | https://icecast.omroep.nl/3fm-bb-mp3\n"
        + "NPO Klassiek | https://icecast.omroep.nl/radio4-bb-mp3\n"
        + "NPO Radio 5 | https://icecast.omroep.nl/radio5-bb-mp3\n";

    static List<Queue> stations() {
        List<Queue> r = new ArrayList<>();
        if (!STATIONS.exists()) {
            STATIONS.getParentFile().mkdirs();
            try (Writer w = new OutputStreamWriter(new FileOutputStream(STATIONS), StandardCharsets.UTF_8)) {
                w.write(STATIONS_DEFAULT);
            } catch (IOException ignored) { }
        }
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(STATIONS), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                line = line.trim();
                int bar = line.indexOf('|');
                if (line.startsWith("#") || bar < 1) continue;
                String url = line.substring(bar + 1).trim();
                if (!url.startsWith("http")) continue;
                Queue q = new Queue();
                q.kind = KIND_RADIO;
                q.title = line.substring(0, bar).trim();
                q.key = "radio:" + q.title;
                q.paths = new String[]{url};
                q.names = new String[]{q.title};
                r.add(q);
            }
        } catch (IOException ignored) { }
        return r;
    }

    // ---------- Piraten.FM (Dutch pirate stations; only the ones on air right now) ----------

    static final String PIRATES = "https://piraten.fm";

    /**
     * Fetch the stations that are live at this moment. The list changes all the time (stations go on
     * and off the air), so it is always fetched fresh and never cached. Sorted by listeners.
     */
    static List<Queue> pirates() throws IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(PIRATES + "/stations/").openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "repunkt-music/1.0");
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            StringBuilder b = new StringBuilder();
            try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) b.append(line);
            }
            org.json.JSONArray a = new org.json.JSONArray(b.toString());
            List<Queue> r = new ArrayList<>();
            List<Integer> listeners = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                org.json.JSONObject o = a.getJSONObject(i);
                String id = o.optString("id", "");
                if (!id.matches("[A-Za-z0-9]+")) continue;
                Queue q = new Queue();
                q.kind = KIND_RADIO;
                q.title = o.optString("name", id).trim();
                q.key = "pirate:" + id;
                q.paths = new String[]{PIRATES + "/stations/" + id + "/listen/mp3"};
                String where = o.optString("location", "").trim();
                String freq = o.optString("frequency", "").trim();
                int n = o.optInt("listeners", 0);
                StringBuilder sub = new StringBuilder(where);
                if (!freq.isEmpty()) sub.append(sub.length() > 0 ? " · " : "").append(freq);
                sub.append(sub.length() > 0 ? " · " : "").append(n).append(n == 1 ? " listener" : " listeners");
                q.names = new String[]{sub.toString()};
                r.add(q);
                listeners.add(n);
            }
            Integer[] idx = new Integer[r.size()];
            for (int i = 0; i < idx.length; i++) idx[i] = i;
            Arrays.sort(idx, (x, y) -> listeners.get(y) - listeners.get(x));
            List<Queue> sorted = new ArrayList<>();
            for (int i : idx) sorted.add(r.get(i));
            return sorted;
        } catch (org.json.JSONException e) {
            throw new IOException("bad station list");
        } finally {
            c.disconnect();
        }
    }

    static String clock(long ms) {
        long s = Math.max(0, ms / 1000);
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                         : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }
}
