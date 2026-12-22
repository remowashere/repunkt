package com.repunkt.dock;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The JSON API behind the session check. */
final class Api {
    static final String CODES = "com.repunkt.codes", CODES_ADD = "com.repunkt.codes.ADD";
    static final String CODES_PERMISSION = "com.repunkt.codes.permission.ADD";
    static final Uri BOLD_LAYOUT = Uri.parse("content://com.repunkt.bold.layout");
    static final long SPACE_MARGIN = 20L * 1024 * 1024;

    private final Server server;
    private final Context ctx;

    Api(Server s) { server = s; ctx = s.ctx; }

    Http.Resp handle(Http.Req r) throws IOException, Http.Fail, JSONException {
        String m = r.method;
        switch (r.path) {
            case "/api/music":    need(m, "GET");  return Http.ok(Store.listing());
            case "/api/files":    need(m, "PUT");  return upload(r);
            case "/api/mkdir":    need(m, "POST"); return mkdir(r.json());
            case "/api/rename":   need(m, "POST"); return rename(r.json());
            case "/api/delete":   need(m, "POST"); return delete(r.json());
            case "/api/radio":
                if ("GET".equals(m)) return Http.ok(Radio.read());
                need(m, "PUT");
                Radio.write(r.json().getJSONArray("stations"));
                return Http.ok();
            case "/api/2fa":
                if ("GET".equals(m)) return handoffState(r.query.get("id"));
                need(m, "POST");
                return handoff(r.json().optString("uri", ""));
            case "/api/status":   need(m, "GET");  return Http.ok(status());
            case "/api/launcher":
                if ("GET".equals(m)) return launcher("get", null);
                need(m, "PUT");
                return launcher("set", r.json().toString());
            default: return Http.error(404, "No such API");
        }
    }

    private static void need(String have, String want) throws Http.Fail {
        if (!want.equals(have)) throw new Http.Fail(405, want + " only");
    }

    // ---------- music ----------

    private Http.Resp upload(Http.Req r) throws IOException, Http.Fail, JSONException {
        String rel = r.query.get("path");
        File f = Store.resolve(rel, false);
        if (!Store.allowedFile(f.getName())) return Http.error(415, "Only audio files and cover images (jpg, png): " + f.getName());
        if (r.length < 0) return Http.error(411, "Send a Content-Length");
        if (Store.dir(f)) return Http.error(409, "A folder with that name exists");
        File root = Store.rootOf(rel), dir = f.getParentFile();
        Store.mkdirs(root, dir);
        if (dir.getUsableSpace() - SPACE_MARGIN < r.length) return Http.error(507, "Not enough free space on the phone");

        String[] parts = rel.split("/");
        String label = parts.length > 2 ? parts[1] : f.getName();   // album / book folder, else the file
        long done = num(r.header("x-dock-done")), total = num(r.header("x-dock-total"));
        File part = new File(dir, "." + f.getName() + ".part");
        server.uploadStarted();
        try {
            r.continue100();
            InputStream in = r.in;
            byte[] buf = new byte[64 * 1024];
            long got = 0, lastTouch = 0;
            try (FileOutputStream o = new FileOutputStream(part)) {
                while (got < r.length) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, r.length - got));
                    if (n < 0) throw new EOFException();
                    o.write(buf, 0, n);
                    got += n;
                    int pct = total > 0 && done >= 0 && done + r.length <= total
                        ? (int) ((done + got) * 100 / total) : (int) (got * 100 / Math.max(1, r.length));
                    Dock.activity = "Receiving " + label + " — " + pct + "%";
                    Dock.changedSoon();
                    if (got - lastTouch > 4 * 1024 * 1024) { lastTouch = got; server.touch(); }
                }
                o.getFD().sync();
            }
            if (f.exists() && !f.delete()) throw new Http.Fail(500, "Cannot replace " + f.getName());
            if (!part.renameTo(f)) throw new Http.Fail(500, "Cannot save " + f.getName());
            Dock.activity = "Received " + label;
            Dock.changed();
            return Http.ok(new JSONObject().put("ok", true).put("path", rel).put("size", got));
        } catch (IOException | Http.Fail e) {
            part.delete();
            Dock.activity = "Upload stopped";
            Dock.changed();
            throw e;
        } finally {
            server.uploadEnded();
        }
    }

    private static long num(String s) {
        try { return s == null ? -1 : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return -1; }
    }

    private Http.Resp mkdir(JSONObject b) throws Http.Fail {
        String rel = b.optString("path");
        File d = Store.resolve(rel, false);
        if (d.exists()) return Http.error(409, "Already exists");
        Store.mkdirs(Store.rootOf(rel), d);
        return Http.ok();
    }

    private Http.Resp rename(JSONObject b) throws Http.Fail {
        String rel = b.optString("path"), name = b.optString("name").trim();
        File src = Store.resolve(rel, false);
        if (!src.exists()) return Http.error(404, "Not found");
        Store.checkName(name);
        boolean folder = Store.dir(src);
        if (!folder && !Store.allowedFile(name)) return Http.error(415, "Keep an audio or image extension");
        File dst = new File(src.getParentFile(), name);
        Store.inside(Store.rootOf(rel), dst);
        if (dst.exists() && !dst.getName().equalsIgnoreCase(src.getName())) return Http.error(409, "That name is taken");
        if (!src.renameTo(dst)) return Http.error(500, "Cannot rename");
        return Http.ok();
    }

    private Http.Resp delete(JSONObject b) throws Http.Fail {
        String rel = b.optString("path");
        File f = Store.resolve(rel, false);
        if (!f.exists() && !Store.link(f)) return Http.error(404, "Not found");
        Store.delete(f);
        return Http.ok();
    }

    // ---------- 2FA hand-off to the Codes app ----------

    private Http.Resp handoff(String uri) throws Http.Fail, JSONException {
        uri = uri.trim();
        String low = uri.toLowerCase(Locale.ROOT);
        if (!(low.startsWith("otpauth://totp/") || low.startsWith("otpauth://hotp/") || low.startsWith("otpauth-migration://")))
            return Http.error(400, "Not an otpauth:// or otpauth-migration:// link");
        if (uri.length() > 16_000) return Http.error(400, "Link too long");
        PackageManager pm = ctx.getPackageManager();
        try { pm.getPackageInfo(CODES, 0); } catch (PackageManager.NameNotFoundException e) {
            return Http.error(404, "The Codes app is not installed on the phone");
        }
        if (pm.resolveActivity(new Intent(CODES_ADD).setPackage(CODES), 0) == null)
            return Http.error(409, "This version of Codes cannot add codes from Dock");
        if (ctx.checkSelfPermission(CODES_PERMISSION) != PackageManager.PERMISSION_GRANTED)
            return Http.error(409, "Dock may not hand codes to Codes. Reinstall Dock after Codes.");
        if (Dock.openHandoff() != null) return Http.error(409, "Another code is waiting for confirmation on the phone");
        Dock.Handoff h = new Dock.Handoff(Server.token().substring(0, 16), uri);
        Dock.HANDOFFS.put(h.id, h);
        // Bring Dock's screen forward; it starts Codes and collects the result.
        ctx.startActivity(new Intent(ctx, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .putExtra("handoff", h.id));
        Dock.changed();
        return Http.ok(new JSONObject().put("id", h.id));
    }

    private Http.Resp handoffState(String id) throws JSONException {
        Dock.openHandoff();   // expire stale ones
        Dock.Handoff h = id == null ? null : Dock.HANDOFFS.get(id);
        if (h == null) return Http.error(404, "Unknown request");
        JSONObject o = new JSONObject().put("state", h.state);
        if ("added".equals(h.state)) o.put("added", h.added);
        if (h.error != null) o.put("error", h.error);
        return Http.ok(o);
    }

    // ---------- phone status ----------

    private JSONObject status() throws JSONException {
        JSONObject o = new JSONObject();
        Intent b = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int st = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            o.put("battery", new JSONObject()
                .put("percent", level < 0 ? -1 : level * 100 / Math.max(1, scale))
                .put("charging", st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
                .put("plugged", b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
                .put("temperature", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0));
        }
        o.put("storage", new JSONObject().put("free", Store.free()).put("total", Store.total()));
        WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        WifiInfo wi = wm == null ? null : wm.getConnectionInfo();
        JSONObject w = new JSONObject().put("address", server.addr.getHostAddress());
        if (wi != null) {
            String ssid = wi.getSSID();
            if (ssid != null && !ssid.contains("unknown ssid")) w.put("ssid", ssid.replace("\"", ""));
            w.put("rssi", wi.getRssi()).put("linkMbps", wi.getLinkSpeed()).put("frequency", wi.getFrequency());
        }
        o.put("wifi", w);
        o.put("device", new JSONObject().put("model", Build.MANUFACTURER + " " + Build.MODEL)
            .put("android", Build.VERSION.RELEASE).put("build", Build.DISPLAY)
            .put("uptimeMin", SystemClock.elapsedRealtime() / 60_000));
        PackageManager pm = ctx.getPackageManager();
        List<PackageInfo> pkgs = new ArrayList<>(pm.getInstalledPackages(0));
        Collections.sort(pkgs, (x, y) -> x.packageName.compareTo(y.packageName));
        JSONArray apps = new JSONArray();
        for (PackageInfo p : pkgs) {
            if (!p.packageName.startsWith("com.repunkt.")) continue;
            ApplicationInfo ai = p.applicationInfo;
            apps.put(new JSONObject().put("package", p.packageName)
                .put("name", ai == null ? p.packageName : String.valueOf(pm.getApplicationLabel(ai)))
                .put("version", p.versionName == null ? "" : p.versionName).put("code", p.versionCode)
                .put("updated", p.lastUpdateTime));
        }
        o.put("apps", apps);
        return o;
    }

    // ---------- Bold launcher layout ----------

    private Http.Resp launcher(String method, String json) throws JSONException {
        Bundle res;
        try {
            res = ctx.getContentResolver().call(BOLD_LAYOUT, method, json, null);
        } catch (SecurityException e) {
            return Http.error(409, "Dock may not change Bold's layout (both must be signed with the same key)");
        } catch (IllegalArgumentException e) {
            return Http.error(404, "The Bold launcher is not installed or too old");
        } catch (RuntimeException e) {
            return Http.error(502, "Bold did not answer: " + e.getClass().getSimpleName());
        }
        if (res == null) return Http.error(404, "The Bold launcher is not installed or too old");
        String err = res.getString("error");
        if (err != null) return Http.error(400, err);
        if ("get".equals(method)) {
            String j = res.getString("json");
            if (j == null) return Http.error(502, "Bold sent no layout");
            return Http.ok(new JSONObject(j));
        }
        return res.getBoolean("ok") ? Http.ok() : Http.error(502, "Bold did not confirm");
    }
}
