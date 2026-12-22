package com.repunkt.dock;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/** Minimal HTTP/1.1 request parsing and response writing. One request per connection. */
final class Http {
    private Http() { }

    static final int MAX_HEAD = 16 * 1024;
    static final int MAX_BODY = 64 * 1024;

    /** A protocol-level failure that maps straight to a status code. */
    static final class Fail extends Exception {
        final int status;
        Fail(int status, String msg) { super(msg); this.status = status; }
    }

    static final class Req {
        String method, path, ip;
        final Map<String, String> query = new HashMap<>();
        final Map<String, String> headers = new HashMap<>();
        long length = -1;
        InputStream in;
        OutputStream out;
        private boolean continued;

        String header(String name) { return headers.get(name); }

        /** Send "100 Continue" once if the client asked for it; call before reading the body. */
        void continue100() throws IOException {
            if (continued) return;
            continued = true;
            String e = headers.get("expect");
            if (e != null && e.equalsIgnoreCase("100-continue")) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        }

        /** The body as JSON (max 64 KB). An empty body is an empty object. */
        JSONObject json() throws IOException, Fail {
            if (length > MAX_BODY) throw new Fail(413, "Request too large");
            if (length <= 0) return new JSONObject();
            continue100();
            byte[] b = new byte[(int) length];
            int got = 0;
            while (got < b.length) {
                int n = in.read(b, got, b.length - got);
                if (n < 0) throw new EOFException();
                got += n;
            }
            try {
                return new JSONObject(new String(b, StandardCharsets.UTF_8));
            } catch (JSONException e) {
                throw new Fail(400, "Bad JSON");
            }
        }

        String cookie(String name) {
            String c = headers.get("cookie");
            if (c == null) return null;
            for (String part : c.split(";")) {
                int eq = part.indexOf('=');
                if (eq > 0 && part.substring(0, eq).trim().equals(name)) return part.substring(eq + 1).trim();
            }
            return null;
        }
    }

    /** Read the request line and headers. Returns null if the client closed without sending anything. */
    static Req read(InputStream in) throws IOException, Fail {
        ByteArrayOutputStream head = new ByteArrayOutputStream(1024);
        int c, b = 0, d = 0;   // the two bytes before c
        while (true) {
            c = in.read();
            if (c < 0) {
                if (head.size() == 0) return null;
                throw new EOFException();
            }
            head.write(c);
            if (head.size() > MAX_HEAD) throw new Fail(431, "Headers too large");
            if (c == '\n' && (d == '\n' || (d == '\r' && b == '\n'))) break;
            b = d; d = c;
        }
        String[] lines = new String(head.toByteArray(), StandardCharsets.ISO_8859_1).split("\r?\n");
        String[] rl = lines[0].split(" ");
        if (rl.length != 3 || !rl[2].startsWith("HTTP/1.")) throw new Fail(400, "Bad request line");
        Req r = new Req();
        r.method = rl[0].toUpperCase(Locale.ROOT);
        String target = rl[1];
        int q = target.indexOf('?');
        r.path = q < 0 ? target : target.substring(0, q);
        if (q >= 0) parseQuery(target.substring(q + 1), r.query);
        for (int i = 1; i < lines.length; i++) {
            String l = lines[i];
            int colon = l.indexOf(':');
            if (colon <= 0) continue;
            String k = l.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            // re-decode header values as UTF-8 where browsers send it raw
            String v = new String(l.substring(colon + 1).trim().getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
            r.headers.put(k, v);
        }
        if (r.headers.containsKey("transfer-encoding")) throw new Fail(411, "Send a Content-Length");
        String cl = r.headers.get("content-length");
        if (cl != null) {
            try { r.length = Long.parseLong(cl.trim()); } catch (NumberFormatException e) { throw new Fail(400, "Bad Content-Length"); }
            if (r.length < 0) throw new Fail(400, "Bad Content-Length");
        }
        r.in = in;
        return r;
    }

    static void parseQuery(String s, Map<String, String> into) throws Fail {
        for (String kv : s.split("&")) {
            if (kv.isEmpty()) continue;
            int eq = kv.indexOf('=');
            try {
                String k = URLDecoder.decode(eq < 0 ? kv : kv.substring(0, eq), "UTF-8");
                String v = eq < 0 ? "" : URLDecoder.decode(kv.substring(eq + 1), "UTF-8");
                into.put(k, v);
            } catch (IllegalArgumentException | IOException e) {
                throw new Fail(400, "Bad query");
            }
        }
    }

    /** A complete response with a known length. */
    static final class Resp {
        final int status;
        final String type;
        final byte[] body;
        final Map<String, String> headers = new LinkedHashMap<>();
        Resp(int status, String type, byte[] body) { this.status = status; this.type = type; this.body = body; }
        Resp header(String k, String v) { headers.put(k, v); return this; }
    }

    static Resp json(int status, JSONObject o) {
        return new Resp(status, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8));
    }

    static Resp ok(JSONObject o) { return json(200, o); }

    static Resp ok() {
        try { return ok(new JSONObject().put("ok", true)); } catch (JSONException e) { throw new RuntimeException(e); }
    }

    static Resp error(int status, String msg) {
        try { return json(status, new JSONObject().put("error", msg)); } catch (JSONException e) { throw new RuntimeException(e); }
    }

    static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob: data:; "
        + "media-src http: https: blob:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

    static void write(OutputStream out, Resp r, boolean head) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(reason(r.status)).append("\r\n");
        sb.append("Content-Type: ").append(r.type).append("\r\n");
        sb.append("Content-Length: ").append(r.body.length).append("\r\n");
        sb.append("Connection: close\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("X-Content-Type-Options: nosniff\r\n");
        sb.append("X-Frame-Options: DENY\r\n");
        sb.append("Referrer-Policy: no-referrer\r\n");
        sb.append("Content-Security-Policy: ").append(CSP).append("\r\n");
        for (Map.Entry<String, String> e : r.headers.entrySet()) sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (!head) out.write(r.body);
        out.flush();
    }

    static String reason(int s) {
        switch (s) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 411: return "Length Required";
            case 413: return "Payload Too Large";
            case 415: return "Unsupported Media Type";
            case 421: return "Misdirected Request";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            case 503: return "Service Unavailable";
            case 507: return "Insufficient Storage";
            default: return s >= 500 ? "Server Error" : "Status";
        }
    }
}
