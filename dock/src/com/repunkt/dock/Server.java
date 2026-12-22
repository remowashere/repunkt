package com.repunkt.dock;

import android.content.Context;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The HTTP server: one port on the Wi-Fi address, a pool of four workers, one request per
 * connection. Serves the web page from assets and the JSON API (see Api).
 *
 * Security: private-range clients only; Host must be our address (no DNS rebinding);
 * API calls need the X-Dock header (forces a CORS preflight that we never answer, so other
 * sites cannot call us) and a matching Origin when one is sent; a session cookie
 * (HttpOnly, SameSite=Strict) obtained with the 6-digit code; 5 wrong codes block an IP.
 */
final class Server {
    static final String TAG = "dock";
    static final int MAX_FAILS = 5, MAX_TOTAL_FAILS = 25;
    static final SecureRandom RND = new SecureRandom();

    final Context ctx;
    final InetAddress addr;
    final int port;
    final String host;          // "10.0.0.5:8080"
    volatile String code;
    final Api api;

    private final Set<String> sessions = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> fails = new ConcurrentHashMap<>();
    private final AtomicInteger totalFails = new AtomicInteger();
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final AtomicInteger uploads = new AtomicInteger();
    private volatile long last = System.currentTimeMillis();
    private volatile boolean running;
    private ServerSocket ss;
    private ThreadPoolExecutor pool;

    Server(Context ctx, InetAddress addr, int port) {
        this.ctx = ctx.getApplicationContext();
        this.addr = addr;
        this.port = port;
        this.host = addr.getHostAddress() + ":" + port;
        this.code = newCode();
        this.api = new Api(this);
    }

    static String newCode() { return String.format(Locale.ROOT, "%06d", RND.nextInt(1_000_000)); }

    static String token() {
        byte[] b = new byte[32];
        RND.nextBytes(b);
        StringBuilder sb = new StringBuilder(64);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 255));
        return sb.toString();
    }

    long lastRequest() { return last; }
    boolean busy() { return uploads.get() > 0; }
    void touch() { last = System.currentTimeMillis(); DockService s = DockService.I; if (s != null) s.touched(); }
    void uploadStarted() { uploads.incrementAndGet(); }
    void uploadEnded() { uploads.decrementAndGet(); }

    void start() throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(addr, port), 16);
        pool = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
        running = true;
        Thread t = new Thread(this::acceptLoop, "dock-accept");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (IOException ignored) { }
        for (Socket s : open) try { s.close(); } catch (IOException ignored) { }
        if (pool != null) pool.shutdownNow();
        sessions.clear();
        fails.clear();
        code = null;
    }

    private void acceptLoop() {
        while (running) {
            Socket s;
            try { s = ss.accept(); } catch (IOException e) { if (running) Log.w(TAG, "accept: " + e); break; }
            InetAddress peer = s.getInetAddress();
            if (!isPrivate(peer)) {
                Log.w(TAG, "refused non-private client " + peer.getHostAddress());
                close(s);
                continue;
            }
            try {
                pool.execute(() -> serve(s));
            } catch (RejectedExecutionException e) {
                close(s);
            }
        }
    }

    private static void close(Socket s) { try { s.close(); } catch (IOException ignored) { } }

    /** 10/8, 172.16/12, 192.168/16, 169.254/16 and IPv6 link-local. */
    static boolean isPrivate(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 16) return a.isLinkLocalAddress();
        int x = b[0] & 255, y = b[1] & 255;
        return x == 10 || (x == 172 && y >= 16 && y <= 31) || (x == 192 && y == 168) || (x == 169 && y == 254);
    }

    private void serve(Socket s) {
        open.add(s);
        String ip = s.getInetAddress().getHostAddress();
        Http.Req r = null;
        int status = 0;
        try {
            s.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(s.getInputStream(), 16 * 1024);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 16 * 1024);
            Http.Resp resp;
            try {
                r = Http.read(in);
                if (r == null) return;
                r.ip = ip;
                r.out = out;
                resp = route(r);
            } catch (Http.Fail f) {
                resp = Http.error(f.status, f.getMessage());
            } catch (JSONException e) {
                resp = Http.error(400, "Bad JSON");
            }
            status = resp.status;
            Http.write(out, resp, r != null && "HEAD".equals(r.method));
        } catch (SocketTimeoutException e) {
            status = -1;
        } catch (IOException e) {
            status = -2;
        } catch (RuntimeException e) {
            Log.e(TAG, "handler crashed", e);
            status = 500;
        } finally {
            open.remove(s);
            close(s);
            if (r != null) Log.i(TAG, r.method + " " + r.path + " " + status + " " + ip);   // path only: no query, no body
        }
    }

    private Http.Resp route(Http.Req r) throws IOException, Http.Fail, JSONException {
        String h = r.header("host");
        if (h == null || !h.equalsIgnoreCase(host)) return Http.error(421, "Open Dock at http://" + host);
        touch();
        if (!r.path.startsWith("/api/")) return statics(r);

        // CSRF: our page always sends X-Dock; a cross-site page cannot without a preflight we never grant.
        if (!"1".equals(r.header("x-dock"))) return Http.error(403, "Missing X-Dock header");
        String origin = r.header("origin");
        if (origin != null && !origin.equalsIgnoreCase("http://" + host)) return Http.error(403, "Cross-site request refused");
        if (r.length > Http.MAX_BODY && !r.path.equals("/api/files")) return Http.error(413, "Request too large");

        boolean authed = authed(r);
        if (r.path.equals("/api/me")) {
            return Http.ok(new JSONObject().put("auth", authed).put("blocked", blocked(r.ip)));
        }
        if (r.path.equals("/api/login")) return login(r);
        if (!authed) return Http.error(401, "Sign in with the code shown on the phone");
        if (!r.ip.equals(Dock.client)) { Dock.client = r.ip; Dock.changed(); }
        if (r.path.equals("/api/logout")) {
            sessions.remove(r.cookie("dock"));
            return Http.ok().header("Set-Cookie", "dock=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
        }
        return api.handle(r);
    }

    private boolean authed(Http.Req r) {
        String t = r.cookie("dock");
        return t != null && sessions.contains(t);
    }

    private boolean blocked(String ip) {
        Integer n = fails.get(ip);
        return n != null && n >= MAX_FAILS;
    }

    private Http.Resp login(Http.Req r) throws IOException, Http.Fail, JSONException {
        if (!"POST".equals(r.method)) return Http.error(405, "POST only");
        if (blocked(r.ip)) return Http.error(429, "Too many wrong codes. Restart Dock on the phone.");
        String given = r.json().optString("code", "").trim();
        String want = code;
        if (want != null && given.length() == 6
                && MessageDigest.isEqual(given.getBytes(StandardCharsets.US_ASCII), want.getBytes(StandardCharsets.US_ASCII))) {
            String t = token();
            sessions.add(t);
            fails.remove(r.ip);
            Dock.client = r.ip;
            Dock.changed();
            Log.i(TAG, "signed in: " + r.ip);
            return Http.ok().header("Set-Cookie", "dock=" + t + "; Path=/; HttpOnly; SameSite=Strict");
        }
        int n = fails.merge(r.ip, 1, Integer::sum);
        Log.w(TAG, "wrong code from " + r.ip + " (" + n + ")");
        if (totalFails.incrementAndGet() >= MAX_TOTAL_FAILS) {
            // many guesses from several addresses: change the code (shown on the phone)
            totalFails.set(0);
            code = newCode();
            Dock.code = code;
            Dock.changed();
        }
        if (n >= MAX_FAILS) return Http.error(429, "Too many wrong codes. Restart Dock on the phone.");
        return Http.error(403, "Wrong code (" + (MAX_FAILS - n) + " tries left)");
    }

    // ---------- the web page ----------

    private Http.Resp statics(Http.Req r) throws IOException {
        if (!"GET".equals(r.method) && !"HEAD".equals(r.method)) return Http.error(405, "GET only");
        String name, type;
        switch (r.path) {
            case "/": case "/index.html": name = "index.html"; type = "text/html; charset=utf-8"; break;
            case "/app.js": name = "app.js"; type = "text/javascript; charset=utf-8"; break;
            case "/icons.js": name = "icons.js"; type = "text/javascript; charset=utf-8"; break;
            case "/app.css": name = "app.css"; type = "text/css; charset=utf-8"; break;
            case "/favicon.ico": return new Http.Resp(204, "text/plain", new byte[0]);
            default: return new Http.Resp(404, "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.UTF_8));
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream in = ctx.getAssets().open(name)) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        }
        return new Http.Resp(200, type, b.toByteArray());
    }
}
