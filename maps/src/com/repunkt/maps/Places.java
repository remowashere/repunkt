package com.repunkt.maps;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;

/** Saved places, kept as a JSON array in the app's private files (files/places.json). */
final class Places {
    private final File file, tmp;
    final List<Place> list = new ArrayList<>();

    Places(Context c) {
        file = new File(c.getFilesDir(), "places.json");
        tmp = new File(c.getFilesDir(), "places.json.tmp");
        load();
    }

    private void load() {
        list.clear();
        if (!file.exists()) return;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] b = new byte[(int) file.length()];
            int n = 0;
            while (n < b.length) { int r = in.read(b, n, b.length - n); if (r < 0) break; n += r; }
            JSONArray a = new JSONArray(new String(b, 0, n, "UTF-8"));
            for (int i = 0; i < a.length(); i++) list.add(Place.from(a.getJSONObject(i)));
        } catch (Exception ignored) { } // unreadable file: start empty rather than crash
    }

    /** Write the list: to a temporary file first, then rename, so a crash never leaves half a file. */
    boolean save() {
        try {
            JSONArray a = new JSONArray();
            for (Place p : list) a.put(p.json());
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(a.toString(1).getBytes("UTF-8"));
                out.getFD().sync();
            }
            return tmp.renameTo(file);
        } catch (Exception e) {
            return false;
        }
    }

    void add(Place p) { list.add(0, p); save(); }

    void remove(int i) { if (i >= 0 && i < list.size()) { list.remove(i); save(); } }
}
