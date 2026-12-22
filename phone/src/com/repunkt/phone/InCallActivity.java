package com.repunkt.phone;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.telecom.Call;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import com.repunkt.ui.Ui;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The call screen, shown over the lock screen.
 *
 * Incoming:  Call or Punkt answer · End or hold Back reject · Up/Down or Back silence the ringer.
 * In a call: End hang up · 0-9 send tones · * speaker · # mute (hold * or # to send that tone) ·
 *            Up/Down call volume · Punkt menu (hold, swap, mute, speaker, hang up) · Call resume a held call ·
 *            Back leaves the screen (the call goes on; the notification or the Call key brings it back) ·
 *            hold Back hang up.
 * Call waiting: a second ringing call is shown on top; answering puts the current call on hold.
 */
public class InCallActivity extends Activity implements CallService.Listener {
    final Handler h = new Handler();
    AudioManager am;
    CallView view;
    Ui.Rows menu;
    final List<Runnable> actions = new ArrayList<>();
    boolean menuOpen;
    List<Call> calls = Collections.emptyList();
    String lastName = "";
    final java.util.Map<Call, String> names = new java.util.HashMap<>(); // contact lookups, refreshed per call change
    long endedAt;          // uptime when the last call disappeared, 0 while there are calls
    String flash; long flashAt;

    final Runnable tick = new Runnable() {
        @Override public void run() { view.invalidate(); h.postDelayed(this, 1000); }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        view = new CallView(this);
        menu = new Ui.Rows(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(view);
        root.addView(menu);
        setContentView(root);
        showMenu(false);
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        CallService.listener = this;
        changed();
        h.post(tick);
    }

    @Override protected void onPause() {
        super.onPause();
        if (CallService.listener == this) CallService.listener = null;
        h.removeCallbacksAndMessages(null);
    }

    /** Called by the service on every call change (and by us). */
    @Override public void changed() {
        CallService s = CallService.I;
        calls = s == null ? Collections.<Call>emptyList() : s.calls();
        if (calls.isEmpty()) {
            if (endedAt == 0) endedAt = SystemClock.uptimeMillis();
            showMenu(false);
            h.postDelayed(this::finishIfIdle, 1500);
        } else {
            endedAt = 0;
            names.clear(); // re-read on every change: the number or caller name can arrive late
            for (Call c : calls) names.put(c, CallService.name(this, c));
            lastName = nameOf(CallService.primary(calls));
            if (menuOpen) buildMenu();
        }
        view.invalidate();
    }

    void finishIfIdle() {
        CallService s = CallService.I;
        if (s == null || s.calls().isEmpty()) finish();
    }

    Call primary() { return CallService.primary(calls); }

    String nameOf(Call c) {
        String n = names.get(c);
        return n != null ? n : CallService.name(this, c);
    }

    Call withState(int state) {
        for (Call c : calls) if (c.getState() == state) return c;
        return null;
    }

    boolean ringing() { Call p = primary(); return p != null && p.getState() == Call.STATE_RINGING; }

    void say(String s) { flash = s; flashAt = SystemClock.uptimeMillis(); view.invalidate(); }

    // ---------- actions ----------

    void answer() {
        Call r = withState(Call.STATE_RINGING);
        if (r != null) r.answer(VideoProfile.STATE_AUDIO_ONLY); // Telecom puts an active call on hold first
    }

    void reject() {
        Call r = withState(Call.STATE_RINGING);
        if (r != null) r.reject(false, null);
    }

    /** End the call in front: the active (or dialling) one, else a held one. */
    void hangUp() {
        Call p = null;
        for (Call c : calls) if (c.getState() != Call.STATE_RINGING && c.getState() != Call.STATE_HOLDING) p = c;
        if (p == null) p = withState(Call.STATE_HOLDING);
        if (p == null && ringing()) { reject(); return; }
        if (p != null) p.disconnect();
    }

    void silence() {
        try { ((TelecomManager) getSystemService(TELECOM_SERVICE)).silenceRinger(); } catch (Exception ignored) { }
        say(getString(R.string.silenced));
    }

    void volume(int dir) {
        am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, dir, 0);
        say(getString(R.string.volume_n, am.getStreamVolume(AudioManager.STREAM_VOICE_CALL),
            am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)));
    }

    void tone(char c, boolean down) {
        Call a = withState(Call.STATE_ACTIVE);
        if (a == null) return;
        if (down) a.playDtmfTone(c); else a.stopDtmfTone();
    }

    /** A short tone for a held * or #, whose plain press does speaker/mute. */
    void shortTone(char c) {
        Call a = withState(Call.STATE_ACTIVE);
        if (a == null) return;
        a.playDtmfTone(c);
        h.postDelayed(a::stopDtmfTone, 200);
        say(getString(R.string.tone_sent, String.valueOf(c)));
    }

    void speaker() {
        CallService s = CallService.I;
        if (s == null) return;
        boolean on = !s.speaker();
        s.toggleSpeaker();
        say(getString(on ? R.string.speaker_on : R.string.speaker_off));
    }

    void mute() {
        CallService s = CallService.I;
        if (s == null) return;
        boolean on = !s.muted();
        s.toggleMute();
        say(getString(on ? R.string.muted : R.string.unmuted));
    }

    // ---------- menu (Punkt) ----------

    void buildMenu() {
        List<Ui.Item> it = new ArrayList<>();
        actions.clear();
        Call active = withState(Call.STATE_ACTIVE), held = withState(Call.STATE_HOLDING), ring = withState(Call.STATE_RINGING);
        CallService s = CallService.I;
        if (ring != null) {
            it.add(new Ui.Item(getString(active != null ? R.string.answer_hold : R.string.answer), nameOf(ring), null));
            actions.add(this::answer);
            it.add(new Ui.Item(getString(R.string.reject))); actions.add(this::reject);
        }
        if (active != null && held != null) {
            it.add(new Ui.Item(getString(R.string.swap), nameOf(held), null));
            actions.add(held::unhold); // Telecom holds the active call first
        } else if (held != null) {
            it.add(new Ui.Item(getString(R.string.resume))); actions.add(held::unhold);
        } else if (active != null && active.getDetails().can(Call.Details.CAPABILITY_HOLD)) {
            it.add(new Ui.Item(getString(R.string.hold))); actions.add(active::hold);
        }
        if (s != null) {
            it.add(new Ui.Item(getString(s.muted() ? R.string.unmute : R.string.mute))); actions.add(this::mute);
            it.add(new Ui.Item(getString(s.speaker() ? R.string.earpiece : R.string.speaker))); actions.add(this::speaker);
        }
        it.add(new Ui.Item(getString(R.string.hang_up))); actions.add(this::hangUp);
        int keep = menuOpen ? Math.min(menu.selected(), it.size() - 1) : 0;
        menu.set(it, keep);
    }

    void showMenu(boolean on) {
        menuOpen = on;
        if (on) buildMenu();
        menu.hint = "";
        menu.setVisibility(on ? View.VISIBLE : View.GONE);
        view.setVisibility(on ? View.GONE : View.VISIBLE);
        (on ? menu : view).requestFocus();
    }

    // ---------- keys ----------

    boolean longPressed; // the current * / # / Back press turned into a long press

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_ENDCALL) { if (ringing()) reject(); else hangUp(); return true; }
        if (menuOpen) {
            switch (c) {
                case KeyEvent.KEYCODE_DPAD_UP: menu.move(-1); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN: menu.move(1); return true;
                case KeyEvent.KEYCODE_BACK: showMenu(false); return true;
                case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                    int i = menu.selected();
                    showMenu(false);
                    if (i >= 0 && i < actions.size()) actions.get(i).run();
                    return true;
                }
                default: return true;
            }
        }
        if (calls.isEmpty()) { if (c == KeyEvent.KEYCODE_BACK) finish(); return true; }
        if (e.getRepeatCount() == 0) longPressed = false;
        if (ringing()) {
            switch (c) {
                case KeyEvent.KEYCODE_CALL: case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: answer(); return true;
                case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN: silence(); return true;
                case KeyEvent.KEYCODE_BACK: e.startTracking(); return true;
                case KeyEvent.KEYCODE_POUND: case KeyEvent.KEYCODE_STAR:
                    if (calls.size() > 1) { e.startTracking(); return true; } // in a call: still mute/speaker
                    return true;
                default: return true; // swallow digits so nothing happens by accident
            }
        }
        if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) {
            if (e.getRepeatCount() == 0) tone((char) ('0' + c - KeyEvent.KEYCODE_0), true);
            return true;
        }
        switch (c) {
            case KeyEvent.KEYCODE_STAR: case KeyEvent.KEYCODE_POUND: case KeyEvent.KEYCODE_BACK:
                e.startTracking(); return true;
            case KeyEvent.KEYCODE_DPAD_UP: volume(AudioManager.ADJUST_RAISE); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: volume(AudioManager.ADJUST_LOWER); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: showMenu(true); return true;
            case KeyEvent.KEYCODE_CALL: {
                Call held = withState(Call.STATE_HOLDING);
                if (held != null && withState(Call.STATE_ACTIVE) == null) held.unhold();
                return true;
            }
        }
        return super.onKeyDown(c, e);
    }

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        if (menuOpen || calls.isEmpty()) return true;
        longPressed = true;
        switch (c) {
            case KeyEvent.KEYCODE_BACK: if (ringing()) reject(); else hangUp(); return true;
            case KeyEvent.KEYCODE_STAR: shortTone('*'); return true;
            case KeyEvent.KEYCODE_POUND: shortTone('#'); return true;
        }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        if (menuOpen || calls.isEmpty()) return true;
        if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) { tone('0', false); return true; }
        boolean shortPress = e.isTracking() && !longPressed && !e.isCanceled(); // its key-down was ours
        switch (c) {
            case KeyEvent.KEYCODE_BACK:
                if (shortPress) { if (ringing()) silence(); else moveTaskToBack(true); }
                return true;
            case KeyEvent.KEYCODE_STAR: if (shortPress) speaker(); return true;
            case KeyEvent.KEYCODE_POUND: if (shortPress) mute(); return true;
        }
        return super.onKeyUp(c, e);
    }

    // ---------- drawing ----------

    class CallView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k;

        CallView(Context c) {
            super(c);
            k = Ui.scale(c);
            p.setTypeface(Ui.FONT);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
        }

        @Override protected void onDraw(Canvas cv) {
            cv.drawColor(Ui.BG);
            float w = getWidth(), H = getHeight();
            Call c = primary();
            CallService s = CallService.I;

            // top line: state, and the timer on the right
            String state = c == null ? getString(R.string.call_ended) : CallService.stateText(InCallActivity.this, c);
            if (c != null && c.getState() == Call.STATE_RINGING && calls.size() > 1) state = getString(R.string.call_waiting);
            p.setTextSize(ROW() * 0.8f); p.setColor(Ui.DIM);
            cv.drawText(state, Ui.FOCUS_X + 2, 26 * k, p);
            if (c != null && c.getState() == Call.STATE_ACTIVE) {
                String t = timer(c.getDetails().getConnectTimeMillis());
                p.setColor(Ui.FG);
                cv.drawText(t, w - 8 * k - p.measureText(t), 26 * k, p);
            }

            // name large, number below
            String name = c == null ? lastName : nameOf(c);
            p.setTextSize(Ui.FOCUS_T * k); p.setColor(Ui.FG);
            cv.drawText(Ui.fit(p, name, w - 2 * Ui.FOCUS_X), Ui.FOCUS_X, 84 * k, p);
            String nr = c == null ? "" : Dial.pretty(InCallActivity.this, CallService.number(c));
            if (!nr.isEmpty() && !nr.equals(name)) {
                p.setTextSize(ROW() * 0.8f); p.setColor(Ui.DIM);
                cv.drawText(Ui.fit(p, nr, w - 2 * Ui.FOCUS_X), Ui.FOCUS_X + 2, 112 * k, p);
            }

            // the other call, if any
            float y = 146 * k;
            p.setTextSize(ROW() * 0.8f); p.setColor(Ui.DIM);
            for (Call o : calls) {
                if (o == c) continue;
                String what = o.getState() == Call.STATE_HOLDING ? getString(R.string.held_x, nameOf(o))
                    : getString(R.string.current_x, nameOf(o));
                cv.drawText(Ui.fit(p, what, w - 2 * Ui.FOCUS_X), Ui.FOCUS_X + 2, y, p);
                y += 24 * k;
            }

            // flags: mute / speaker
            if (s != null && c != null && c.getState() != Call.STATE_RINGING) {
                StringBuilder f = new StringBuilder();
                if (s.muted()) f.append(getString(R.string.flag_muted));
                if (s.speaker()) f.append(f.length() > 0 ? " · " : "").append(getString(R.string.flag_speaker));
                if (f.length() > 0) {
                    p.setColor(Ui.FG);
                    cv.drawText(f.toString(), Ui.FOCUS_X + 2, H - 30 * k, p);
                }
            }

            // bottom: a fresh message, else the key hint
            String bottom;
            if (flash != null && SystemClock.uptimeMillis() - flashAt < 2500) bottom = flash;
            else if (c == null) bottom = "";
            else if (c.getState() == Call.STATE_RINGING) bottom = getString(R.string.hint_ringing);
            else bottom = getString(R.string.hint_call);
            p.setTextSize(14 * k); p.setColor(Ui.DIM);
            float bw = p.measureText(bottom);
            cv.drawText(Ui.fit(p, bottom, w - 10), Math.max(5, (w - bw) / 2), H - 5 * k, p);
        }

        float ROW() { return Ui.ROW_T * k; }
    }

    static String timer(long since) {
        if (since <= 0) return "";
        long s = Math.max(0, (System.currentTimeMillis() - since) / 1000);
        return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%d:%02d", s / 60, s % 60);
    }
}
