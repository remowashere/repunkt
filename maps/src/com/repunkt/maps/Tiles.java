package com.repunkt.maps;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * OpenStreetMap raster tiles: a small in-memory cache of decoded bitmaps over a disk cache over the
 * network.
 *
 * Follows the OSM tile usage policy (https://operations.osmfoundation.org/policies/tiles/):
 * an identifying User-Agent, at most two connections, a disk cache, no refetch of a tile younger
 * than 7 days (older ones are revalidated with If-Modified-Since, and still shown meanwhile), only
 * tiles that are on screen are fetched — no prefetching.
 *
 * Disk cache: cache/tiles/z/x/y.png. A file's modification time is the time it was last fetched or
 * revalidated, which also drives eviction: above 50 MB the oldest files go until 40 MB is left. Tiles
 * in view get revalidated weekly and so stay young; unused areas age out first.
 */
final class Tiles {
    static final String USER_AGENT = "repunkt-maps/1.0 (+https://github.com/remowashere/repunkt)";
    private static final String URL_FMT = "https://tile.openstreetmap.org/%d/%d/%d.png";
    private static final long FRESH_MS = 7L * 24 * 3600 * 1000;
    private static final long CAP = 50L << 20, TRIM_TO = 40L << 20;
    private static final long RETRY_MS = 30000;          // after a failure, leave a tile alone this long
    private static final int MEMORY_TILES = 30;           // decoded RGB_565 tiles: 30 × 128 KB ≈ 4 MB

    /** Who uses the tiles: says which are still wanted, and hears when one has arrived. */
    interface Owner {
        boolean wanted(int z, int x, int y);
        void loaded();
    }

    private final Context app;
    private final File dir;
    private final Owner owner;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> memory = new LruCache<>(MEMORY_TILES);
    private final Set<String> busy = Collections.synchronizedSet(new HashSet<String>());
    private final Map<String, Long> failed = new ConcurrentHashMap<>();
    private final ExecutorService disk = Executors.newSingleThreadExecutor();
    private final ExecutorService net = Executors.newFixedThreadPool(2);   // policy: max 2 connections
    private long total = -1;                              // bytes on disk; -1 until counted (disk thread only)
    private final BitmapFactory.Options decode = new BitmapFactory.Options();

    Tiles(Context c, Owner owner) {
        app = c.getApplicationContext();
        dir = new File(c.getCacheDir(), "tiles");
        this.owner = owner;
        decode.inPreferredConfig = Bitmap.Config.RGB_565;
        disk.execute(this::trim);                         // count (and trim) the cache once at start
    }

    void shutdown() { ui.removeCallbacksAndMessages(null); disk.shutdownNow(); net.shutdownNow(); }

    private static String key(int z, int x, int y) { return z + "/" + x + "/" + y; }

    private File file(int z, int x, int y) { return new File(dir, z + "/" + x + "/" + y + ".png"); }

    /** Already-decoded tile, or null. Never starts a load (used for the blurry stand-in from a lower zoom). */
    Bitmap cached(int z, int x, int y) { return memory.get(key(z, x, y)); }

    /** The tile if it is in memory; otherwise null, and it is loaded (disk, then network) in the background. */
    Bitmap get(int z, int x, int y) {
        String k = key(z, x, y);
        Bitmap b = memory.get(k);
        if (b != null) return b;
        Long f = failed.get(k);
        if (f != null && System.currentTimeMillis() - f < RETRY_MS) return null;
        if (!busy.add(k)) return null;                    // already on its way
        try {
            disk.execute(() -> fromDisk(z, x, y, k));
        } catch (Exception e) {
            busy.remove(k);                               // after shutdown
        }
        return null;
    }

    private void fromDisk(int z, int x, int y, String k) {
        File f = file(z, x, y);
        if (f.exists()) {
            Bitmap b = BitmapFactory.decodeFile(f.getPath(), decode);
            if (b != null) {
                memory.put(k, b);
                ui.post(owner::loaded);
                if (System.currentTimeMillis() - f.lastModified() > FRESH_MS && online()) {
                    fetch(z, x, y, k, f, true);           // stale: shown now, revalidated in the background
                } else {
                    busy.remove(k);
                }
                return;
            }
            f.delete();                                   // broken file
        }
        if (!owner.wanted(z, x, y)) { busy.remove(k); return; }   // scrolled away meanwhile
        if (!online()) { markFailed(k); return; }
        fetch(z, x, y, k, f, false);
    }

    private void fetch(int z, int x, int y, String k, File f, boolean revalidate) {
        try {
            net.execute(() -> download(z, x, y, k, f, revalidate));
        } catch (Exception e) {
            busy.remove(k);
        }
    }

    private void download(int z, int x, int y, String k, File f, boolean revalidate) {
        // The view may have moved on while this waited in the queue: then skip it (not for a revalidation
        // of a tile already on screen — that is cheap and keeps the cache fresh).
        if (!revalidate && !owner.wanted(z, x, y)) { busy.remove(k); return; }
        HttpURLConnection http = null;
        try {
            http = (HttpURLConnection) new URL(String.format(java.util.Locale.US, URL_FMT, z, x, y)).openConnection();
            http.setConnectTimeout(10000);
            http.setReadTimeout(15000);
            http.setRequestProperty("User-Agent", USER_AGENT);
            if (revalidate) http.setIfModifiedSince(f.lastModified());
            int code = http.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                f.setLastModified(System.currentTimeMillis());
                return;
            }
            if (code != 200) { markFailed(k); return; }
            ByteArrayOutputStream buf = new ByteArrayOutputStream(32768);
            try (InputStream in = http.getInputStream()) {
                byte[] b = new byte[8192];
                for (int n; (n = in.read(b)) > 0; ) {
                    buf.write(b, 0, n);
                    if (buf.size() > (1 << 20)) throw new Exception("tile too large");
                }
            }
            byte[] png = buf.toByteArray();
            Bitmap bmp = BitmapFactory.decodeByteArray(png, 0, png.length, decode);
            if (bmp == null) { markFailed(k); return; }
            memory.put(k, bmp);
            ui.post(owner::loaded);
            final File target = f;
            disk.execute(() -> store(target, png));
        } catch (Exception e) {
            markFailed(k);
        } finally {
            if (http != null) http.disconnect();
            busy.remove(k);
        }
    }

    private void markFailed(String k) {
        failed.put(k, System.currentTimeMillis());
        busy.remove(k);
        // Once the pause is over, redraw so tiles still on screen get another try.
        ui.postDelayed(owner::loaded, RETRY_MS + 100);
    }

    /** Write a tile to disk (disk thread): temporary file, then rename. */
    private void store(File f, byte[] png) {
        try {
            f.getParentFile().mkdirs();
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(png); }
            long old = f.exists() ? f.length() : 0;
            if (!tmp.renameTo(f)) { tmp.delete(); return; }
            if (total >= 0) total += png.length - old;
            if (total > CAP) trim();
        } catch (Exception ignored) { }
    }

    /** Count the disk cache and, when above the cap, delete the least recently fetched tiles (disk thread). */
    private void trim() {
        List<File> files = new ArrayList<>();
        collect(dir, files);
        long sum = 0;
        for (File f : files) sum += f.length();
        if (sum > CAP) {
            final Map<File, Long> time = new java.util.HashMap<>();
            for (File f : files) time.put(f, f.lastModified());  // read once: sorting must see stable values
            Collections.sort(files, (a, b) -> Long.compare(time.get(a), time.get(b)));
            for (File f : files) {
                if (sum <= TRIM_TO) break;
                long n = f.length();
                if (f.delete()) sum -= n;
            }
        }
        total = sum;
    }

    private static void collect(File d, List<File> out) {
        File[] list = d.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.isDirectory()) collect(f, out);
            else if (f.getName().endsWith(".tmp")) f.delete();   // left over from a crash
            else out.add(f);
        }
    }

    private boolean online() {
        ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo n = cm == null ? null : cm.getActiveNetworkInfo();
        return n != null && n.isConnected();
    }
}
