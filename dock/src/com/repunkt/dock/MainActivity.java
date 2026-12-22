package com.repunkt.dock;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import com.repunkt.ui.Ui;

/**
 * Dock's screen: shows the address and pairing code while the server runs.
 * Opening Dock starts the server; Punkt or Back stops it. Also starts the Codes app's
 * add screen when the browser hands over a 2FA link (startActivityForResult needs an Activity).
 */
public class MainActivity extends Activity {
    static final int REQ_CODES = 7;

    Screen screen;
    boolean resumed;
    Dock.Handoff inFlight;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        screen = new Screen(this);
        setContentView(screen);
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        if (b == null && !Dock.running && getIntent().getStringExtra("handoff") == null) startServer();
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        Ui.window(this);
        Dock.listener = this::refresh;
        refresh();
    }

    @Override protected void onPause() {
        resumed = false;
        if (Dock.listener != null) Dock.listener = null;
        super.onPause();
    }

    void startServer() {
        Dock.reason = null;
        startForegroundService(new Intent(this, DockService.class));
        screen.starting = true;
        screen.invalidate();
    }

    void stopServer() {
        startService(new Intent(this, DockService.class).setAction(DockService.STOP));
    }

    void refresh() {
        if (Dock.running || Dock.reason != null) screen.starting = false;
        if (Dock.running) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        screen.invalidate();
        maybeHandOff();
    }

    /** Start Codes for a waiting hand-off. The URI leaves Dock's memory here. */
    void maybeHandOff() {
        if (!resumed || inFlight != null) return;
        Dock.Handoff h = Dock.openHandoff();
        if (h == null || !"waiting".equals(h.state)) return;
        String uri = h.uri;
        h.uri = null;
        if (uri == null) { h.finish("error", "Nothing to add"); return; }
        try {
            h.state = "started";
            inFlight = h;
            startActivityForResult(new Intent(Api.CODES_ADD).setPackage(Api.CODES).putExtra("uri", uri), REQ_CODES);
        } catch (ActivityNotFoundException e) {
            inFlight = null;
            h.finish("error", "The Codes app is not installed");
        } catch (SecurityException e) {
            inFlight = null;
            h.finish("error", "Dock may not hand codes to Codes. Reinstall Dock after Codes.");
        }
        Log.i("dock", "2FA hand-off " + h.state);
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_CODES) return;
        Dock.Handoff h = inFlight;
        inFlight = null;
        if (h == null) return;
        String err = data == null ? null : data.getStringExtra("error");
        if (result == RESULT_OK) {
            h.added = data == null ? 0 : data.getIntExtra("added", 0);
            h.finish("added", null);
        } else if (err != null) {
            h.finish("error", err);
        } else {
            h.finish("cancelled", null);
        }
        Log.i("dock", "2FA hand-off " + h.state);
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
                if (Dock.running) stopServer(); else if (!screen.starting) startServer();
                return true;
            case KeyEvent.KEYCODE_BACK:
                e.startTracking();   // close on release (onKeyUp), as Android does
                return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override public boolean onKeyUp(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) { close(); return true; }
        return super.onKeyUp(code, e);
    }

    @Override public void onBackPressed() { close(); }

    /** Back: stop the server and leave. */
    void close() {
        if (Dock.running || screen.starting) stopServer();
        finish();
    }

    /** The whole screen, drawn by hand (320×240). */
    static final class Screen extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k;
        boolean starting;

        Screen(Context c) {
            super(c);
            k = Ui.scale(c);
            p.setTypeface(Ui.FONT);
            setFocusable(false);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), hgt = getHeight();
            float x = Ui.FOCUS_X + 3, y;
            p.setColor(Ui.DIM); p.setTextSize(16 * k);
            c.drawText("Dock", x, 22 * k, p);
            Context ctx = getContext();
            if (Dock.running && Dock.url != null) {
                String hostPort = Dock.url.substring("http://".length());
                y = 50 * k;
                p.setColor(Ui.DIM); p.setTextSize(14 * k);
                c.drawText(ctx.getString(R.string.open_browser) + ":  http://", x, y, p);
                y += 30 * k;
                p.setColor(Ui.FG); p.setTextSize(fitSize(hostPort, 28 * k, w - 2 * x));
                c.drawText(hostPort, x, y, p);
                y += 24 * k;
                p.setColor(Ui.DIM); p.setTextSize(14 * k);
                c.drawText(ctx.getString(R.string.code), x, y, p);
                y += 44 * k;
                String code = Dock.code == null ? "" : Dock.code.substring(0, 3) + " " + Dock.code.substring(3);
                p.setColor(Ui.FG); p.setTextSize(44 * k);
                c.drawText(code, x, y, p);
                y += 26 * k;
                p.setTextSize(16 * k); p.setColor(Ui.DIM);
                String who = Dock.client == null ? ctx.getString(R.string.waiting) : ctx.getString(R.string.connected, Dock.client);
                c.drawText(Ui.fit(p, who, w - 2 * x), x, y, p);
                if (Dock.activity != null) {
                    y += 20 * k;
                    p.setColor(Ui.FG);
                    c.drawText(Ui.fit(p, Dock.activity, w - 2 * x), x, y, p);
                }
                hint(c, ctx.getString(R.string.hint_on), w, hgt);
            } else {
                y = Ui.HEAD * k;
                p.setColor(Ui.FG); p.setTextSize(Ui.FOCUS_T * k);
                c.drawText(starting ? ctx.getString(R.string.starting) : ctx.getString(R.string.off), x, y, p);
                if (!starting && Dock.reason != null) {
                    p.setColor(Ui.DIM); p.setTextSize(18 * k);
                    y += 30 * k;
                    for (String line : wrap(Dock.reason, w - 2 * x)) { c.drawText(line, x, y, p); y += 22 * k; }
                }
                hint(c, ctx.getString(R.string.hint_off), w, hgt);
            }
        }

        float fitSize(String s, float size, float width) {
            p.setTextSize(size);
            float m = p.measureText(s);
            return m <= width ? size : size * width / m;
        }

        java.util.List<String> wrap(String s, float width) {
            java.util.List<String> out = new java.util.ArrayList<>();
            StringBuilder line = new StringBuilder();
            for (String word : s.split(" ")) {
                String t = line.length() == 0 ? word : line + " " + word;
                if (p.measureText(t) > width && line.length() > 0) { out.add(line.toString()); line = new StringBuilder(word); }
                else { line.setLength(0); line.append(t); }
            }
            if (line.length() > 0) out.add(line.toString());
            return out;
        }

        void hint(Canvas c, String s, int w, int h) {
            p.setTextSize(14 * k); p.setColor(Ui.DIM);
            float hw = p.measureText(s);
            c.drawText(s, Math.max(5, (w - hw) / 2), h - 5 * k, p);
        }
    }
}
