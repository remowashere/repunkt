package com.repunkt.chat;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Connection to our own mp02-gateway (see server/mp02-gateway/README.md).
 *
 * Credentials are not in the code. They arrive once as the file Download/mp02_chat.txt on the phone
 * (lines url=…, token=…, optionally cf_id=… and cf_secret=… for Cloudflare Access), are copied into the
 * app's private preferences, and the file is deleted afterwards.
 */
final class Gateway {
    static final String FILE = "mp02_chat.txt";

    final String url, token, cfId, cfSecret;

    private Gateway(String url, String token, String cfId, String cfSecret) {
        this.url = url; this.token = token; this.cfId = cfId; this.cfSecret = cfSecret;
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("gw", Context.MODE_PRIVATE); }

    /** The configured connection, or null. First imports a new file from Download/. */
    static Gateway load(Context c) {
        SharedPreferences p = prefs(c);
        File f = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FILE);
        if (f.isFile()) {
            try (FileInputStream in = new FileInputStream(f)) {
                SharedPreferences.Editor e = p.edit();
                for (String line : new String(readAll(in), "UTF-8").split("\n")) {
                    int i = line.indexOf('=');
                    if (i <= 0) continue;
                    String k = line.substring(0, i).trim(), v = line.substring(i + 1).trim();
                    if (k.equals("url") || k.equals("token") || k.equals("cf_id") || k.equals("cf_secret")) e.putString(k, v);
                }
                e.commit();
            } catch (Exception ignored) { }
            if (!f.delete()) f.deleteOnExit();
        }
        String u = p.getString("url", ""), t = p.getString("token", "");
        if (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (!u.startsWith("https://") || t.isEmpty()) return null; // HTTPS only (cleartext is off in the manifest)
        return new Gateway(u, t, p.getString("cf_id", ""), p.getString("cf_secret", ""));
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192]; int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        return out.toByteArray();
    }

    static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    static final class ApiError extends Exception {
        final int code;
        ApiError(int code, String m) { super(m); this.code = code; }
    }

    private HttpURLConnection open(String path, int readMs) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url + path).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(readMs);
        h.setRequestProperty("Authorization", "Bearer " + token);
        if (!cfId.isEmpty()) {
            h.setRequestProperty("CF-Access-Client-Id", cfId);
            h.setRequestProperty("CF-Access-Client-Secret", cfSecret);
        }
        return h;
    }

    private static byte[] response(HttpURLConnection h) throws Exception {
        int code = h.getResponseCode();
        if (code != 200) {
            String m = "HTTP " + code;
            try (InputStream e = h.getErrorStream()) {
                if (e != null) m = new JSONObject(new String(readAll(e), "UTF-8")).optString("error", m);
            } catch (Exception ignored) { }
            throw new ApiError(code, m);
        }
        try (InputStream in = h.getInputStream()) { return readAll(in); }
    }

    JSONObject get(String path, int readMs) throws Exception {
        HttpURLConnection h = open(path, readMs);
        try { return new JSONObject(new String(response(h), "UTF-8")); } finally { h.disconnect(); }
    }

    JSONObject post(String path, String type, byte[] body) throws Exception {
        return post(path, type, body, 60000);
    }

    JSONObject post(String path, String type, byte[] body, int readMs) throws Exception {
        HttpURLConnection h = open(path, readMs);
        h.setDoOutput(true);
        h.setRequestMethod("POST");
        h.setRequestProperty("Content-Type", type);
        h.setFixedLengthStreamingMode(body.length);
        try {
            try (OutputStream o = h.getOutputStream()) { o.write(body); }
            return new JSONObject(new String(response(h), "UTF-8"));
        } finally { h.disconnect(); }
    }

    JSONObject json(String path, JSONObject body) throws Exception {
        return post(path, "application/json; charset=utf-8", body.toString().getBytes("UTF-8"));
    }

    // --- the gateway API

    JSONObject rooms() throws Exception { return get("/v1/rooms", 20000); }

    JSONObject messages(String room, String before) throws Exception {
        return get("/v1/rooms/" + enc(room) + "/messages?limit=30" + (before == null || before.isEmpty() ? "" : "&before=" + enc(before)), 30000);
    }

    void send(String room, String text, String txn) throws Exception {
        json("/v1/rooms/" + enc(room) + "/send", new JSONObject().put("body", text).put("txn", txn));
    }

    void voice(String room, File f, long ms, String mime) throws Exception {
        byte[] b;
        try (FileInputStream in = new FileInputStream(f)) { b = readAll(in); }
        post("/v1/rooms/" + enc(room) + "/voice?ms=" + ms, mime, b);
    }

    /** Dictation: send a recording to the gateway and get the recognised text back (no message in the room). */
    String transcribe(File f, String mime) throws Exception {
        byte[] b;
        try (FileInputStream in = new FileInputStream(f)) { b = readAll(in); }
        return post("/v1/transcribe", mime, b, 120000).optString("text", "");
    }

    void markRead(String room, String event) throws Exception {
        json("/v1/rooms/" + enc(room) + "/read", new JSONObject().put("event", event));
    }

    /** Load an attachment into a file (the app's cache). */
    void media(String room, String event, File target) throws Exception {
        HttpURLConnection h = open("/v1/media/" + enc(room) + "/" + enc(event), 60000);
        try {
            byte[] b = response(h);
            try (FileOutputStream o = new FileOutputStream(target)) { o.write(b); }
        } finally { h.disconnect(); }
    }

    /** Waits for something new (version greater than 'since'); returns the current version. */
    long waitNext(long since, int sec) throws Exception {
        return get("/v1/wait?since=" + since + "&s=" + sec, (sec + 15) * 1000).optLong("version", since);
    }

    static JSONArray empty() { return new JSONArray(); }
}
