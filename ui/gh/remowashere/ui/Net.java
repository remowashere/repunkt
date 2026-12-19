package gh.remowashere.ui;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * A thin client for an app's own backend (a single endpoint you host yourself).
 *
 * Nothing about the server lives in the code. The address is one line in
 * <code>MP02/server.txt</code> on the phone; with no file (or an empty one) the networking is simply
 * off and {@link #call} reports it. The access key arrives once as a hand-off file in
 * <code>Download/mp02_token_&lt;app&gt;.txt</code>, is taken into the app's private settings on first
 * use and the file is then deleted (see {@link Files#consume}).
 *
 * Original implementation. Licensed MIT with the rest of repunkt.
 */
public final class Net {

    /** One-line file holding the backend address; empty or missing turns networking off. */
    public static final String SERVER_FILE = "MP02/server.txt";

    private static final int CONNECT_MS = 10000, READ_GET_MS = 15000, READ_POST_MS = 60000;

    private Net() { }

    /** The configured address, or "" when none is set. Only http:// and https:// are accepted. */
    public static String server() {
        String s = Files.firstLine(Files.inStorage(SERVER_FILE));
        return s.startsWith("https://") || s.startsWith("http://") ? s : "";
    }

    /** Whether a usable server address is configured. */
    public static boolean active() {
        return !server().isEmpty();
    }

    /**
     * The access token for this app, picking up a hand-off file the first time it exists.
     * Each app has its own file ({@code mp02_token_<app>.txt}); the older shared {@code mp02_token.txt}
     * still works as a fallback, so an upgrade keeps its key.
     */
    public static String token(Context c) {
        SharedPreferences prefs = c.getSharedPreferences("netz", Context.MODE_PRIVATE);
        String stored = prefs.getString("token", "");

        String name = c.getPackageName();
        name = name.substring(name.lastIndexOf('.') + 1);
        String handoff = Files.consume(Files.inDownloads("mp02_token_" + name + ".txt"));
        if (handoff.isEmpty() && stored.isEmpty())
            handoff = Files.consume(Files.inDownloads("mp02_token.txt"));

        if (!handoff.isEmpty()) {
            prefs.edit().putString("token", handoff).commit();
            return handoff;
        }
        return stored;
    }

    /**
     * Call the backend: a GET when {@code form} is empty, otherwise a POST with
     * {@code name, value, name, value, …} form fields. Returns the response body as text.
     */
    public static String call(Context c, String query, String... form) throws Exception {
        String base = server();
        if (base.isEmpty()) throw new Exception("No server set up (" + SERVER_FILE + ")");

        boolean post = form.length > 0;
        URL url = new URL(base + (query == null ? "" : "?" + query));
        HttpURLConnection http = (HttpURLConnection) url.openConnection();
        try {
            http.setConnectTimeout(CONNECT_MS);
            http.setReadTimeout(post ? READ_POST_MS : READ_GET_MS);
            http.setRequestProperty("X-Token", token(c));

            if (post) {
                http.setDoOutput(true);
                http.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                byte[] body = encode(form);
                try (OutputStream out = http.getOutputStream()) { out.write(body); }
            }

            int code = http.getResponseCode();
            if (code == 403) throw new Exception("No access");
            if (code != 200) throw new Exception("HTTP " + code);
            try (InputStream in = http.getInputStream()) {
                return new String(Files.readAll(in), "UTF-8");
            }
        } finally {
            http.disconnect();
        }
    }

    private static byte[] encode(String[] form) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < form.length; i += 2) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(form[i], "UTF-8"))
              .append('=')
              .append(URLEncoder.encode(form[i + 1], "UTF-8"));
        }
        return sb.toString().getBytes("UTF-8");
    }
}
