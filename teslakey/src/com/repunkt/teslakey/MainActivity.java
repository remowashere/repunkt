package com.repunkt.teslakey;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Arrays;
import java.util.UUID;

/**
 * Teslakey — a BLE phone key for a Tesla. Opening the app makes the phone the key automatically.
 * Clean status screen; full detail goes to logcat and the hidden debug overlay (toggle with #).
 *   4 = unlock   6 = lock   (while the key is active)
 *   1 = (re)pair (enroll this phone's key; needs a key-card tap on the console)
 *   3 = (re)activate the key    2 = verify session (diagnostic)    0 = stop    # = show/hide log
 *
 * The car recognises this phone only after pairing, which needs a physical key-card tap on the
 * centre console — so the app cannot enrol itself without the owner present at the car.
 * The VIN (used as the session personalisation) is read from vin.txt in the app's external files
 * dir; it is never part of the source. See README.md.
 */
public class MainActivity extends Activity {
    static final UUID SERVICE = uuid(0x0211), TX = uuid(0x0212), RX = uuid(0x0213);
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    static final int ROLE = Proto.ROLE_DRIVER; // ROLE_DRIVER opens + drives; ROLE_OWNER also manages keys

    static UUID uuid(int id) {
        return UUID.fromString(String.format("%08x-b2d1-43f0-9b88-960cebf8b91e", id));
    }

    static final String TAG = "teslakey";
    // palette
    static final int C_GREEN = 0xFF46D17A, C_AMBER = 0xFFE0A33A, C_RED = 0xFFE05A4F,
        C_BLUE = 0xFF5AA9E0, C_GRAY = 0xFF9AA0A6, C_DIM = 0xFFAAAAAA, C_TITLE = 0xFF6E7478;
    final Handler h = new Handler();
    final java.util.List<String> lines = new java.util.ArrayList<>();
    TextView titleView, statusView, subView, ctrlView, debugView;
    Keys keys;

    // what the clean screen currently shows
    String headline = "Teslakey";
    int headColor = Color.WHITE;
    String sub = "";
    String flash;            // transient message (command result / refusal)
    int flashColor;
    long flashUntil;
    int pendingAction = -1;  // which command is in flight, for its result text
    boolean showDebug;       // # toggles the raw log overlay

    BluetoothAdapter adapter;
    BluetoothLeScanner scanner;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic tx, rx;
    boolean busy;

    static final int PAIR = 0, SESSION = 1, KEEPALIVE = 2;
    int mode = PAIR;
    byte[] uuid;        // the challenge we sent (session / keepalive)
    String vin;         // personalization for the session HMAC
    boolean active;     // keepalive: an authenticated session is live
    int lastRssi;       // keepalive: live proximity reading

    // live session state, for signing lock/unlock commands
    byte[] sKey, sEpoch;
    long sClock, sClockAtMs, sCounter, cmdCounter;
    boolean sendingCommand;

    ScanResult best;
    BluetoothDevice dev;
    int tries;
    boolean reached; // services discovered — past the flaky connect phase
    byte[] outbuf;
    int sent, lastChunk, chunk = 20; // 20 = default-MTU fallback; raised after MTU exchange
    byte[] inbuf = new byte[0];

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.BLACK);
        root.setPadding(14, 10, 14, 10);

        titleView = new TextView(this);
        titleView.setText("TESLAKEY");
        titleView.setTextColor(C_TITLE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        titleView.setLetterSpacing(0.35f);
        titleView.setGravity(Gravity.CENTER);

        statusView = new TextView(this);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23);
        statusView.setGravity(Gravity.CENTER);

        subView = new TextView(this);
        subView.setTextColor(C_DIM);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subView.setGravity(Gravity.CENTER);

        ctrlView = new TextView(this);
        ctrlView.setTextColor(Color.WHITE);
        ctrlView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        ctrlView.setGravity(Gravity.CENTER);

        debugView = new TextView(this);
        debugView.setTypeface(Typeface.MONOSPACE);
        debugView.setTextColor(C_GREEN);
        debugView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
        debugView.setVisibility(View.GONE);

        root.addView(titleView, lp(0, 0));
        root.addView(statusView, lp(0, 14));
        root.addView(subView, lp(0, 6));
        root.addView(ctrlView, lp(0, 18));
        root.addView(debugView, lp(0, 0));
        setContentView(root);

        keys = new Keys(this);
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
        draw();
    }

    static LinearLayout.LayoutParams lp(int w, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = topDp;
        return p;
    }

    @Override protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 1);
            return;
        }
        if (!busy) keepAlive(); // opening the app makes the phone your key
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) {
        if (!busy) keepAlive();
    }

    /** Full detail goes to logcat (tag "teslakey") and the hidden debug overlay; the clean screen stays calm. */
    void say(String s) {
        Log.i(TAG, s);
        synchronized (lines) { lines.add(s); while (lines.size() > 12) lines.remove(0); }
        if (showDebug) draw();
    }

    /** Set the headline shown when no key is active (connecting / error / stopped). */
    void setHeadline(String big, int color, String s2) {
        headline = big; headColor = color; sub = s2 == null ? "" : s2;
        draw();
    }

    /** Briefly show a result over the headline, then fall back to the normal screen. */
    void flash(String msg, int color) {
        flash = msg; flashColor = color; flashUntil = SystemClock.uptimeMillis() + 2500;
        draw();
        h.postDelayed(this::draw, 2600);
    }

    String proximity(int r) {
        if (r == 0) return "connected";
        if (r > -62) return "very close";
        if (r > -74) return "close";
        if (r > -84) return "in range";
        return "weak signal";
    }

    /** Render the current state onto the clean screen (or the debug overlay). */
    void draw() {
        runOnUiThread(() -> {
            boolean dbg = showDebug;
            titleView.setVisibility(dbg ? View.GONE : View.VISIBLE);
            statusView.setVisibility(dbg ? View.GONE : View.VISIBLE);
            subView.setVisibility(dbg ? View.GONE : View.VISIBLE);
            if (dbg) {
                ctrlView.setVisibility(View.GONE);
                StringBuilder sb = new StringBuilder();
                synchronized (lines) { for (String l : lines) sb.append(l).append('\n'); }
                debugView.setText(sb.length() == 0 ? "(no log)" : sb.toString());
                debugView.setVisibility(View.VISIBLE);
                return;
            }
            debugView.setVisibility(View.GONE);

            boolean flashing = flash != null && SystemClock.uptimeMillis() < flashUntil;
            String big; int col; String s2; boolean ctrl;
            if (active) {
                big = flashing ? flash : "Key active";
                col = flashing ? flashColor : C_GREEN;
                s2 = flashing ? "" : proximity(lastRssi);
                ctrl = true;
            } else {
                big = flashing ? flash : headline;
                col = flashing ? flashColor : headColor;
                s2 = flashing ? "" : sub;
                ctrl = false;
            }
            statusView.setText(big);
            statusView.setTextColor(col);
            subView.setText(s2);
            subView.setVisibility(s2.isEmpty() ? View.GONE : View.VISIBLE);
            ctrlView.setText("4  Unlock        6  Lock");
            ctrlView.setVisibility(ctrl ? View.VISIBLE : View.GONE);
        });
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_4 && active) { sendCommand(Command.RKE_UNLOCK, "unlock"); return true; }
        if (c == KeyEvent.KEYCODE_6 && active) { sendCommand(Command.RKE_LOCK, "lock"); return true; }
        if (c == KeyEvent.KEYCODE_1) { pair(); return true; }          // (re)pair
        if (c == KeyEvent.KEYCODE_3) { keepAlive(); return true; }     // (re)activate the key
        if (c == KeyEvent.KEYCODE_2) { session(); return true; }       // verify session (diagnostic)
        if (c == KeyEvent.KEYCODE_POUND) { showDebug = !showDebug; draw(); return true; } // show/hide log
        if (c == KeyEvent.KEYCODE_0) { stop("Stopped"); return true; }
        return super.onKeyDown(c, e);
    }

    // --- 1. build the message and scan

    void pair() {
        if (btOff()) return;
        stop(null);
        try {
            outbuf = frame(Proto.pairingMessage(keys.publicKeyRaw(), ROLE));
        } catch (Exception ex) { setHeadline("Key error", C_RED, ""); say("key error: " + ex); return; }
        mode = PAIR;
        setHeadline("Pairing…", C_AMBER, "looking for the car");
        begin("pairing — id " + fp() + ", role " + ROLE);
    }

    /** Verify-only: request session info and check the car's HMAC once. Sends no command. */
    void session() {
        if (btOff() || !haveVin()) return;
        stop(null);
        mode = SESSION;
        setHeadline("Testing session…", C_AMBER, "looking for the car");
        begin("verify session — id " + fp());
    }

    /** Stay active as a key: keep an authenticated session alive for passive entry (screen on). */
    void keepAlive() {
        if (btOff() || !haveVin()) return;
        stop(null);
        mode = KEEPALIVE;
        setHeadline("Searching…", C_AMBER, "for the car");
        begin("start key — id " + fp());
    }

    boolean btOff() {
        if (adapter == null || !adapter.isEnabled()) { setHeadline("Bluetooth is off", C_RED, ""); return true; }
        return false;
    }

    boolean haveVin() {
        vin = loadVin();
        if (vin == null) { setHeadline("VIN missing", C_RED, "put vin.txt on the device"); return false; }
        return true;
    }

    void begin(String msg) {
        busy = true;
        active = false;
        best = null;
        inbuf = new byte[0];
        synchronized (lines) { lines.clear(); }
        say(msg);
        say("searching for the car…");
        scanner = adapter.getBluetoothLeScanner();
        ScanSettings s = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        scanner.startScan(null, s, scan);
        h.postDelayed(connectBest, 3500);
    }

    /** VIN for the session HMAC personalization, from this app's files dir (never committed). */
    String loadVin() {
        try {
            java.io.File f = new java.io.File(getExternalFilesDir(null), "vin.txt");
            if (!f.exists()) return null;
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = 0; while (n < b.length) n += in.read(b, n, b.length - n);
            }
            String v = new String(b, "US-ASCII").trim().toUpperCase();
            return v.isEmpty() ? null : v;
        } catch (Exception e) { return null; }
    }

    /** Parse and cryptographically verify the session response; reports pass/fail. */
    void handleSession(byte[] rm) {
        Session s = Session.parse(rm);
        if (s.sessionInfo == null) {
            // Not a session response. In keepalive these are the car's periodic broadcasts
            // (already in logcat) — ignore on screen, but do surface a command refusal.
            if (s.fault > 0) { say("car fault code " + s.fault); if (active) flash("Car refused (" + s.fault + ")", C_RED); }
            else say("reply (no session): " + hex(rm));
            return;
        }
        if (s.status == Session.STATUS_KEY_NOT_ON_WHITELIST) {
            // The car no longer knows this key (removed in the Tesla app) — guide to re-pair.
            say("key not on whitelist — pairing needed");
            setHeadline("Not paired", C_AMBER, "press 1 to pair this phone");
            stop(null);
            return;
        }
        try {
            boolean ok = s.verify(keys.load().getPrivate(), vin, uuid);
            if (!ok) { say("HMAC MISMATCH"); setHeadline("Verification failed", C_RED, ""); return; }
            if (mode == KEEPALIVE) {
                // capture session state for signing lock/unlock commands
                sKey = s.key;
                sEpoch = s.epochBytes;
                sClock = s.clock;
                sClockAtMs = SystemClock.uptimeMillis();
                sCounter = s.counter;
                cmdCounter = 0;
                if (!active) {
                    active = true;
                    say("KEY ACTIVE — 4=unlock  6=lock");
                    h.removeCallbacks(pollRssi);
                    h.post(pollRssi);
                }
                draw();
            } else {
                say("SESSION OK (counter " + s.counter + ")");
                setHeadline("Session OK ✓", C_GREEN, "key and crypto verified");
            }
        } catch (Exception e) { say("verify error: " + e); setHeadline("Verify error", C_RED, ""); }
    }

    /** Send a signed lock/unlock command over the live session. */
    void sendCommand(int action, String label) {
        if (!active || gatt == null || sKey == null) { say("no active session"); return; }
        if (sendingCommand) return;
        try {
            cmdCounter++;
            long elapsed = (SystemClock.uptimeMillis() - sClockAtMs) / 1000;
            long expires = sClock + elapsed + 30;
            byte[] cmd = Command.build(keys.publicKeyRaw(), sKey, vin, Session.DOMAIN_VEHICLE_SECURITY,
                sEpoch, sCounter + cmdCounter, expires, action);
            outbuf = frame(cmd);
            sendingCommand = true;
            pendingAction = action;
            Log.i(TAG, "cmd tx " + hex(outbuf));
            say(label + "…");
            flash(action == Command.RKE_UNLOCK ? "Unlocking…" : "Locking…", C_BLUE);
            sent = 0;
            writeChunk(gatt);
        } catch (Exception e) { say("command error: " + e); }
    }

    /** Keepalive: read signal strength ~once a second so you can watch proximity while walking up. */
    final Runnable pollRssi = new Runnable() {
        @Override public void run() {
            if (busy && gatt != null) {
                try { gatt.readRemoteRssi(); } catch (Exception ignored) { }
                h.postDelayed(this, 1200);
            }
        }
    };

    /** Keepalive: after a drop, scan afresh and reconnect so the key comes back on its own. */
    final Runnable rescan = new Runnable() {
        @Override public void run() {
            if (!busy) return;
            best = null;
            reached = false;
            if (gatt != null) { try { gatt.close(); } catch (Exception ignored) { } gatt = null; }
            scanner = adapter.getBluetoothLeScanner();
            ScanSettings s = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            scanner.startScan(null, s, scan);
            h.postDelayed(connectBest, 3000);
        }
    };

    /** 2-byte big-endian length prefix, then the payload. */
    static byte[] frame(byte[] msg) {
        byte[] out = new byte[msg.length + 2];
        out[0] = (byte) (msg.length >> 8);
        out[1] = (byte) msg.length;
        System.arraycopy(msg, 0, out, 2, msg.length);
        return out;
    }

    String fp() { try { return keys.fingerprint(); } catch (Exception e) { return "?"; } }

    final ScanCallback scan = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            String n = r.getScanRecord() != null ? r.getScanRecord().getDeviceName() : null;
            if (n == null || !isTesla(n)) return;
            if (best == null || r.getRssi() > best.getRssi()) best = r;
        }
    };

    static boolean isTesla(String n) {
        if (n.startsWith("Tesla ")) return true;
        if (n.length() == 18 && n.charAt(0) == 'S') {
            char last = n.charAt(17);
            return last == 'C' || last == 'D' || last == 'R' || last == 'P';
        }
        return false;
    }

    final Runnable connectBest = new Runnable() {
        @Override public void run() {
            if (scanner != null) try { scanner.stopScan(scan); } catch (Exception ignored) { }
            if (best == null) {
                if (mode == KEEPALIVE && busy) {
                    say("car not in range, keep searching…");
                    setHeadline("No car in range", C_AMBER, "move closer — still searching");
                    h.postDelayed(rescan, 5000);
                } else {
                    setHeadline("No car found", C_RED, "move closer and try again");
                    stop(null);
                }
                return;
            }
            dev = best.getDevice();
            String nm = best.getScanRecord() != null ? best.getScanRecord().getDeviceName() : dev.getAddress();
            int r = best.getRssi();
            say("found: " + nm + " (" + r + " dBm)" + (r < -80 ? " — weak, move closer" : ""));
            setHeadline("Connecting…", C_AMBER, mode == PAIR ? "to the car" : "");
            tries = 0;
            reached = false;
            connect();
        }
    };

    void connect() {
        tries++;
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) { } gatt = null; }
        // First try a direct connect; from the 2nd on use autoConnect, which waits for a sleepy car.
        boolean auto = tries > 2;
        say("connecting… (try " + tries + (auto ? ", waiting" : "") + ")");
        gatt = dev.connectGatt(this, auto, cb, BluetoothDevice.TRANSPORT_LE);
    }

    final Runnable retry = new Runnable() {
        @Override public void run() { if (busy) connect(); }
    };

    // --- 2. connect, discover, enable notifications, send

    final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            Log.i(TAG, "conn status=" + status + " state=" + state);
            if (state == BluetoothGatt.STATE_CONNECTED) {
                ui("connected, requesting MTU…");
                g.requestMtu(517);
            } else if (state == BluetoothGatt.STATE_DISCONNECTED) {
                boolean wasActive = active;
                active = false;
                h.removeCallbacks(pollRssi);
                if (busy && !reached && tries < 6) {
                    ui("connection failed (" + status + "), retrying…");
                    h.postDelayed(retry, tries > 2 ? 2500 : 1200);
                } else if (busy && mode == KEEPALIVE) {
                    ui("connection lost, reconnecting…");
                    setHeadline(wasActive ? "Reconnecting…" : "Searching…", C_AMBER, "");
                    h.postDelayed(rescan, 1500);
                } else {
                    ui("disconnected (status " + status + ")");
                    setHeadline("Disconnected", C_RED, "press 3 to start again");
                    busy = false;
                }
                draw();
            }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            chunk = Math.min(mtu, 1024) - 3;
            if (chunk < 20) chunk = 20;
            ui("MTU " + mtu + " (chunk " + chunk + "), discovering services…");
            g.discoverServices();
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService svc = g.getService(SERVICE);
            if (svc == null) { stopUi("Tesla service 0211 not found"); return; }
            tx = svc.getCharacteristic(TX);
            rx = svc.getCharacteristic(RX);
            if (tx == null || rx == null) { stopUi("characteristic 0212/0213 missing"); return; }
            reached = true;
            g.setCharacteristicNotification(rx, true);
            BluetoothGattDescriptor cccd = rx.getDescriptor(CCCD);
            if (cccd == null) { stopUi("CCCD missing"); return; }
            cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            g.writeDescriptor(cccd);
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (mode != PAIR) { // build a fresh session request (new challenge) each connect
                uuid = new byte[16];
                new java.security.SecureRandom().nextBytes(uuid);
                try { outbuf = frame(Session.sessionInfoRequest(keys.publicKeyRaw(), uuid)); }
                catch (Exception e) { stopUi("key error: " + e); return; }
            }
            Log.i(TAG, "tx " + hex(outbuf));
            ui(mode == PAIR ? "sending pair message (" + outbuf.length + " b)…" : "sending session request…");
            sent = 0;
            writeChunk(g);
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            Log.i(TAG, "write status=" + status + " sent=" + (sent + lastChunk) + "/" + outbuf.length);
            if (status != BluetoothGatt.GATT_SUCCESS) { stopUi("write failed (" + status + ")"); return; }
            sent += lastChunk;
            if (sent < outbuf.length) { writeChunk(g); return; }
            if (sendingCommand) {
                sendingCommand = false;
                say("command sent");
                flash(pendingAction == Command.RKE_UNLOCK ? "Unlocked ✓" : "Locked ✓", C_GREEN);
            } else if (mode == PAIR) {
                say("pair request sent — card requested");
                setHeadline("Tap your key card\non the console", C_BLUE,
                    "then 'Phone Key' appears in the Tesla app");
            } else {
                say("session request sent, waiting for reply…");
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            Log.i(TAG, "rx chunk " + hex(v));
            inbuf = concat(inbuf, v);
            while (inbuf.length >= 2) {
                int len = ((inbuf[0] & 0xff) << 8) | (inbuf[1] & 0xff);
                if (inbuf.length < 2 + len) break;
                byte[] msg = Arrays.copyOfRange(inbuf, 2, 2 + len);
                inbuf = Arrays.copyOfRange(inbuf, 2 + len, inbuf.length);
                Log.i(TAG, "rx msg (" + len + ") " + hex(msg));
                if (mode == SESSION || mode == KEEPALIVE) handleSession(msg);
                else { // PAIR: the car replied after the card tap
                    say("pair reply (" + len + " b): " + hex(msg));
                    setHeadline("Check the Tesla app", C_GREEN,
                        "see 'Phone Key'? then pairing succeeded");
                }
            }
        }

        @Override public void onReadRemoteRssi(BluetoothGatt g, int rssi, int status) {
            lastRssi = rssi;
            if (active && !showDebug) draw();
        }
    };

    void writeChunk(BluetoothGatt g) {
        int n = Math.min(chunk, outbuf.length - sent);
        lastChunk = n;
        tx.setValue(Arrays.copyOfRange(outbuf, sent, sent + n));
        tx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        g.writeCharacteristic(tx);
    }

    // --- helpers

    void ui(String s) { say(s); }
    void stopUi(String s) { runOnUiThread(() -> { setHeadline(s, C_RED, ""); stop(null); }); }

    void stop(String s) {
        h.removeCallbacks(connectBest);
        h.removeCallbacks(retry);
        h.removeCallbacks(pollRssi);
        h.removeCallbacks(rescan);
        if (scanner != null) try { scanner.stopScan(scan); } catch (Exception ignored) { }
        if (gatt != null) { try { gatt.close(); } catch (Exception ignored) { } gatt = null; }
        busy = false;
        active = false;
        if (s != null) { say(s); setHeadline(s, C_GRAY, "3 key · 1 pair"); }
        else draw();
    }

    @Override protected void onPause() { super.onPause(); stop(null); }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
