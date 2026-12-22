package com.repunkt.dock;

import android.os.Environment;
import android.os.StatFs;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Safe access to the two managed folders, /sdcard/Music and /sdcard/Audiobooks.
 * Paths from the browser are relative ("Music/Album/01.mp3"); anything that would resolve
 * outside those two folders is refused.
 */
final class Store {
    private Store() { }

    static final String[] ROOTS = {"Music", "Audiobooks"};
    static final String[] AUDIO = {"mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "flac", "wav"};
    static final String[] IMAGES = {"jpg", "jpeg", "png"};
    static final int MAX_DEPTH = 12;

    static File sd() { return Environment.getExternalStorageDirectory(); }

    static File root(String name) { return new File(sd(), name); }

    static String ext(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static boolean audio(String name) { return Arrays.asList(AUDIO).contains(ext(name)); }

    static boolean allowedFile(String name) { return audio(name) || Arrays.asList(IMAGES).contains(ext(name)); }

    /** One path segment as typed by a user: no separators, no dot-names, nothing awkward for FAT-like storage. */
    static void checkName(String s) throws Http.Fail {
        if (s == null || s.trim().isEmpty()) throw new Http.Fail(400, "Empty name");
        if (!s.equals(s.trim())) throw new Http.Fail(400, "Name starts or ends with a space");
        if (s.startsWith(".")) throw new Http.Fail(400, "Name may not start with a dot");
        if (s.getBytes(StandardCharsets.UTF_8).length > 200) throw new Http.Fail(400, "Name too long");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f || "/\\:*?\"<>|".indexOf(c) >= 0) throw new Http.Fail(400, "Name contains a character that is not allowed: " + s);
        }
    }

    /**
     * Resolve a relative path such as "Music/Album" to a file inside one of the roots.
     * allowRoot: whether the root folder itself is acceptable.
     */
    static File resolve(String rel, boolean allowRoot) throws Http.Fail {
        if (rel == null || rel.isEmpty() || rel.length() > 1000) throw new Http.Fail(400, "Missing or bad path");
        String[] parts = rel.split("/", -1);
        if (!Arrays.asList(ROOTS).contains(parts[0])) throw new Http.Fail(403, "Only Music and Audiobooks can be changed");
        if (parts.length == 1 && !allowRoot) throw new Http.Fail(403, "Not allowed on the top folder");
        File root = root(parts[0]);
        File f = root;
        for (int i = 1; i < parts.length; i++) {
            checkName(parts[i]);
            f = new File(f, parts[i]);
        }
        inside(root, f);
        return f;
    }

    /** Refuse f unless it canonically lies in (or is) root, so a symlink cannot lead elsewhere. */
    static void inside(File root, File f) throws Http.Fail {
        try {
            String r = root.getCanonicalPath();
            String c = f.getCanonicalPath();
            if (!c.equals(r) && !c.startsWith(r + "/")) throw new Http.Fail(403, "Path leaves the allowed folders");
        } catch (IOException e) {
            throw new Http.Fail(400, "Bad path");
        }
    }

    static boolean link(File f) { return Files.isSymbolicLink(f.toPath()); }

    static boolean dir(File f) { return Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS); }

    /** Create the folder dir (and parents) after checking it stays inside its root. */
    static void mkdirs(File root, File dir) throws Http.Fail {
        inside(root, dir);
        if (dir(dir)) return;
        if (dir.exists()) throw new Http.Fail(409, "A file with that name exists: " + dir.getName());
        if (!dir.mkdirs()) throw new Http.Fail(500, "Cannot create folder " + dir.getName());
        inside(root, dir);
    }

    static File rootOf(String rel) { return root(rel.split("/", 2)[0]); }

    /** Delete a file or folder tree; symlinks are removed, never followed. */
    static void delete(File f) throws Http.Fail {
        if (dir(f)) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) delete(k);
        }
        if (!f.delete()) throw new Http.Fail(500, "Cannot delete " + f.getName());
    }

    // ---------- listing ----------

    /** Tree of a folder: {name, path, size, tracks, dirs:[...], files:[{name,size,audio}]}. */
    static JSONObject tree(File dir, String rel, int depth) throws JSONException {
        JSONObject o = new JSONObject().put("name", dir.getName()).put("path", rel);
        JSONArray dirs = new JSONArray(), files = new JSONArray();
        long size = 0;
        int tracks = 0;
        File[] kids = dir.listFiles();
        if (kids != null) {
            Arrays.sort(kids, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File k : kids) {
                String n = k.getName();
                if (n.startsWith(".") || link(k)) continue;
                if (k.isDirectory()) {
                    if (depth >= MAX_DEPTH) continue;
                    JSONObject sub = tree(k, rel + "/" + n, depth + 1);
                    size += sub.getLong("size");
                    tracks += sub.getInt("tracks");
                    dirs.put(sub);
                } else {
                    long l = k.length();
                    boolean a = audio(n);
                    size += l;
                    if (a) tracks++;
                    files.put(new JSONObject().put("name", n).put("size", l).put("audio", a));
                }
            }
        }
        return o.put("size", size).put("tracks", tracks).put("dirs", dirs).put("files", files);
    }

    static JSONObject listing() throws JSONException {
        JSONArray roots = new JSONArray();
        for (String r : ROOTS) {
            File f = root(r);
            JSONObject t = f.isDirectory() ? tree(f, r, 0)
                : new JSONObject().put("name", r).put("path", r).put("size", 0).put("tracks", 0)
                    .put("dirs", new JSONArray()).put("files", new JSONArray());
            roots.put(t);
        }
        return new JSONObject().put("roots", roots).put("free", free()).put("total", total());
    }

    static long free() {
        try { return new StatFs(sd().getPath()).getAvailableBytes(); } catch (Exception e) { return -1; }
    }

    static long total() {
        try { return new StatFs(sd().getPath()).getTotalBytes(); } catch (Exception e) { return -1; }
    }
}
