package com.repunkt.alarms;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import com.repunkt.ui.Ui;
import java.util.Calendar;
import org.json.JSONObject;

/**
 * The ringing screen, shown over the lock screen: the time and the label, large.
 *
 * Punkt, any digit, ▲▼, * or Call = snooze. Hold # (or Back) for 1.5 s = stop; a short press does
 * nothing, so a key bumped in a pocket or half asleep cannot switch the alarm off by accident.
 * Keys in the first half second are ignored (a key that was already being pressed when it appeared).
 */
public class RingActivity extends Activity {
    static final long HOLD_MS = 1500, GUARD_MS = 600;

    final Handler h = new Handler();
    Face face;
    float k;
    long shownAt, holdStart;
    boolean holding;
    String done;              // set once the ring is over: what happened

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Ui.window(this);
        k = Ui.scale(this);
        face = new Face(this);
        setContentView(face);
        shownAt = SystemClock.uptimeMillis();
    }

    /** A new ring while this screen is still up (e.g. showing "Snoozed until …"): start over. */
    @Override protected void onNewIntent(android.content.Intent i) {
        super.onNewIntent(i);
        if (RingService.ringing()) {
            h.removeCallbacksAndMessages(null);
            done = null;
            holding = false;
            shownAt = SystemClock.uptimeMillis();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        h.removeCallbacks(tick);
        h.post(tick);
    }

    @Override protected void onPause() {
        super.onPause();
        h.removeCallbacks(tick);
        holding = false;
        h.removeCallbacks(stopIfHeld);
    }

    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (done == null && !RingService.ringing()) {
                done = RingService.outcome.isEmpty() ? "Stopped" : RingService.outcome;
                h.postDelayed(RingActivity.this::finish, 2000);
            }
            face.invalidate();
            h.postDelayed(this, holding ? 50 : 500);
        }
    };

    final Runnable stopIfHeld = () -> {
        RingService s = RingService.I;
        if (holding && s != null) s.dismiss();
        holding = false;
        face.invalidate();
    };

    static boolean stopKey(int code) { return code == KeyEvent.KEYCODE_POUND || code == KeyEvent.KEYCODE_BACK; }

    static boolean snoozeKey(int code) {
        return (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) || code == KeyEvent.KEYCODE_DPAD_CENTER
            || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
            || code == KeyEvent.KEYCODE_STAR || code == KeyEvent.KEYCODE_CALL;
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (done != null) { if (code == KeyEvent.KEYCODE_BACK) finish(); return true; }
        if (stopKey(code)) {
            if (e.getRepeatCount() == 0) {
                holding = true;
                holdStart = SystemClock.uptimeMillis();
                h.removeCallbacks(stopIfHeld);
                h.postDelayed(stopIfHeld, HOLD_MS);
                h.removeCallbacks(tick);
                h.post(tick);
            }
            return true;
        }
        if (snoozeKey(code)) {
            if (e.getRepeatCount() == 0 && SystemClock.uptimeMillis() - shownAt > GUARD_MS) {
                RingService s = RingService.I;
                if (s != null) s.snooze(0, false);
                h.removeCallbacks(tick);
                h.post(tick);
            }
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override public boolean onKeyUp(int code, KeyEvent e) {
        if (stopKey(code)) {
            holding = false;
            h.removeCallbacks(stopIfHeld);
            face.invalidate();
            return true;
        }
        return snoozeKey(code) || super.onKeyUp(code, e);
    }

    @Override public void onBackPressed() { /* Back is handled as hold-to-stop */ }

    /** Kind of ring, the clock, the label, and the keys; a filling line while # is held. */
    final class Face extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Face(Context c) {
            super(c);
            setDefaultFocusHighlightEnabled(false);
            p.setTypeface(Ui.FONT);
        }

        void centre(Canvas c, String s, float y, float size, int colour) {
            p.setTextSize(size);
            p.setColor(colour);
            s = Ui.fit(p, s, getWidth() - 12);
            c.drawText(s, (getWidth() - p.measureText(s)) / 2, y, p);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Ui.BG);
            float w = getWidth(), hgt = getHeight();
            RingService s = RingService.I;
            JSONObject ev = s != null ? s.ev : null;
            String kind = ev == null ? "alarm" : ev.optString("kind", "alarm");
            String label = ev == null ? "" : ev.optString("label");

            String top = "timer".equals(kind) ? "Timer" : "test".equals(kind) ? "Test alarm" : "snooze".equals(kind) ? "Alarm (snoozed)" : "Alarm";
            centre(c, top, 30 * k, 18 * k, Ui.DIM);

            Calendar now = Calendar.getInstance();
            String time = Alarm.clock(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE));
            float size = 96 * k;
            p.setTextSize(size);
            float tw = p.measureText(time);
            if (tw > w - 16) size *= (w - 16) / tw;
            centre(c, time, 118 * k, size, Ui.FG);

            if (done != null) {
                centre(c, done, 168 * k, 26 * k, Ui.FG);
                return;
            }
            if (!label.isEmpty()) centre(c, label, 162 * k, 28 * k, Ui.FG);

            String hint;
            if (holding) {
                float f = Math.min(1f, (SystemClock.uptimeMillis() - holdStart) / (float) HOLD_MS);
                p.setColor(Ui.FAINT);
                c.drawRect(Ui.ROW_X, hgt - 34 * k, w - Ui.ROW_X, hgt - 32 * k, p);
                p.setColor(Ui.FG);
                c.drawRect(Ui.ROW_X, hgt - 35 * k, Ui.ROW_X + (w - 2 * Ui.ROW_X) * f, hgt - 31 * k, p);
                hint = "Keep holding to stop …";
            } else {
                int min = ev == null ? 9 : Math.max(1, ev.optInt("snooze", 9));
                hint = "Punkt: snooze " + min + " min  ·  hold #: stop";
            }
            centre(c, hint, hgt - 8 * k, 16 * k, Ui.DIM);
        }
    }
}
