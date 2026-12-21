package com.repunkt.bunq;

import android.content.Context;
import android.content.SharedPreferences;
import com.repunkt.ui.Files;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;

/**
 * Connection to our own repunkt-bunq server (see bunq-server/README.md). The bank's API key lives
 * only on that server; this app has a token of its own, which the server can revoke.
 *
 * Credentials arrive once as Download/mp02_bunq.txt (lines url=…, token=…, optionally cf_id=… and
 * cf_secret=… for Cloudflare Access), are copied into the app's private preferences, and the file is
 * deleted. HTTPS only; http://localhost is allowed for testing over adb reverse.
 */
final class Api {
    static final String FILE = "mp02_bunq.txt";

    final String url, token, cfId, cfSecret;

    private Api(String url, String token, String cfId, String cfSecret) {
        this.url = url; this.token = token; this.cfId = cfId; this.cfSecret = cfSecret;
    }

    /** The configured connection, or null. First takes in a new hand-off file from Download/. */
    static Api load(Context c) {
        SharedPreferences p = c.getSharedPreferences("bunq", Context.MODE_PRIVATE);
        File f = Files.inDownloads(FILE);
        if (f.isFile()) {
            String text = Files.consume(f);
            SharedPreferences.Editor e = p.edit();
            for (String line : text.split("\n")) {
                int i = line.indexOf('=');
                if (i <= 0) continue;
                String k = line.substring(0, i).trim(), v = line.substring(i + 1).trim();
                if (k.equals("url") || k.equals("token") || k.equals("cf_id") || k.equals("cf_secret")) e.putString(k, v);
            }
            e.commit();
        }
        String u = p.getString("url", ""), t = p.getString("token", "");
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        boolean ok = u.startsWith("https://") || u.startsWith("http://localhost:");
        if (!ok || t.isEmpty()) return null;
        return new Api(u, t, p.getString("cf_id", ""), p.getString("cf_secret", ""));
    }

    static final class ApiError extends Exception {
        final int code;
        ApiError(int code, String m) { super(m); this.code = code; }
    }

    JSONObject get(String path) throws Exception { return send(path, null, null, 30000); }

    /** POST a body (JSON or audio) and read the JSON answer. */
    JSONObject send(String path, String type, byte[] body, int readMs) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url + path).openConnection();
        try {
            h.setConnectTimeout(10000);
            h.setReadTimeout(readMs);
            h.setUseCaches(false);
            h.setRequestProperty("Authorization", "Bearer " + token);
            h.setRequestProperty("Accept-Language", java.util.Locale.getDefault().toLanguageTag()); // server messages in the phone's language
            if (!cfId.isEmpty()) {
                h.setRequestProperty("CF-Access-Client-Id", cfId);
                h.setRequestProperty("CF-Access-Client-Secret", cfSecret);
            }
            if (body != null) {
                h.setDoOutput(true);
                h.setRequestMethod("POST");
                h.setRequestProperty("Content-Type", type);
                h.setFixedLengthStreamingMode(body.length);
                try (java.io.OutputStream o = h.getOutputStream()) { o.write(body); }
            }
            int code = h.getResponseCode();
            if (code != 200) {
                String m = "HTTP " + code;
                try (InputStream e = h.getErrorStream()) {
                    if (e != null) m = new JSONObject(new String(Files.readAll(e), "UTF-8")).optString("error", m);
                } catch (Exception ignored) { }
                throw new ApiError(code, m);
            }
            try (InputStream in = h.getInputStream()) {
                return new JSONObject(new String(Files.readAll(in), "UTF-8"));
            }
        } finally {
            h.disconnect();
        }
    }

    JSONObject accounts() throws Exception { return get("/v1/accounts"); }

    JSONObject transactions(long account, long before) throws Exception {
        return get("/v1/accounts/" + account + "/tx" + (before > 0 ? "?before=" + before : ""));
    }

    /** The payees of the holder of this account (plus your own accounts), alphabetical. */
    JSONObject payees(long from) throws Exception { return send("/v1/payees?from=" + from, null, null, 60000); }

    JSONObject json(String path, JSONObject body) throws Exception {
        return send(path, "application/json; charset=utf-8", body.toString().getBytes("UTF-8"), 60000);
    }

    /** A recorded clip in, a proposed transfer out (never pays). */
    JSONObject dictate(File f, long from) throws Exception {
        byte[] b;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) { b = Files.readAll(in); }
        return send("/v1/dictate?from=" + from, "audio/mp4", b, 120000);
    }
}
