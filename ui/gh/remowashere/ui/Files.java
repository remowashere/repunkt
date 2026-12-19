package gh.remowashere.ui;

import android.os.Environment;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Small storage helpers shared by repunkt's apps.
 *
 * Two jobs come up again and again on the MP02: reading a short config file the user dropped on the
 * phone, and the "hand-off" pattern — an app ships no secrets in its code, so a token or address is
 * placed once in <code>Download/</code>, read on first launch and then deleted. These helpers keep
 * that logic in one place instead of inlined in every app.
 *
 * Everything is best-effort: a missing or unreadable file yields "" or false rather than throwing,
 * because callers on the home screen must never crash on a slow or absent SD card.
 *
 * Original implementation. Licensed MIT with the rest of repunkt.
 */
public final class Files {

    private Files() { }

    /** A file under the shared storage root, e.g. inStorage("MP02/server.txt"). */
    public static File inStorage(String relativePath) {
        return new File(Environment.getExternalStorageDirectory(), relativePath);
    }

    /** A file in the public Downloads folder, where the user drops config hand-offs. */
    public static File inDownloads(String name) {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name);
    }

    /** Read a stream to the end. The caller owns and closes the stream. */
    public static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
        return out.toByteArray();
    }

    /** The whole file as UTF-8 text, or "" if it cannot be read. */
    public static String readText(File f) {
        if (f == null || !f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            return new String(readAll(in), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** The first line of the file, trimmed, or "" — handy for one-line config files. */
    public static String firstLine(File f) {
        String all = readText(f);
        int nl = all.indexOf('\n');
        return (nl >= 0 ? all.substring(0, nl) : all).trim();
    }

    /** Write bytes, creating parent folders as needed. Returns whether it succeeded. */
    public static boolean write(File f, byte[] data) {
        if (f == null) return false;
        try {
            File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Write UTF-8 text. */
    public static boolean writeText(File f, String text) {
        try {
            return write(f, text.getBytes("UTF-8"));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Read a hand-off file once and delete it: returns its trimmed text, or "" if it was absent.
     * Use for a token or address the user placed in Downloads that should not linger on the phone.
     */
    public static String consume(File f) {
        if (f == null || !f.exists()) return "";
        String text = readText(f).trim();
        f.delete();
        return text;
    }
}
