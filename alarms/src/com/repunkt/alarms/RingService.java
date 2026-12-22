package com.repunkt.alarms;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import org.json.JSONObject;

/**
 * Rings: a foreground service that plays the alarm sound on the alarm stream (volume rising over
 * 30 s, looping), vibrates, keeps the CPU awake and puts {@link RingActivity} over the lock screen.
 *
 * Never silent: if the chosen sound will not play it tries the default alarm sound, then the
 * built-in {@link Tone}; a watchdog checks 3 s in that something is really playing. If the alarm
 * volume is at zero it is raised to half for the ring and put back afterwards.
 *
 * Nobody answers for 10 minutes: it snoozes once by itself, and stops the second time.
 * If the system kills the process while ringing, START_REDELIVER_INTENT starts it ringing again.
 */
public class RingService extends Service {
    static final long RAMP_MS = 30_000, AUTO_SILENCE_MS = 10 * 60_000, WATCHDOG_MS = 3000;
    static final float START_VOLUME = 0.15f;
    static final int NOTE = 1;
    static final AudioAttributes ALARM = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();

    static volatile RingService I;
    /** What happened to the last ring ("Snoozed until 07:09", "Stopped"), for the ring screen. */
    static volatile String outcome = "";
    private static PowerManager.WakeLock bridge;

    JSONObject ev;            // what is ringing now; null when quiet
    long started;             // SystemClock.elapsedRealtime() at the start of this ring
    private MediaPlayer mp;
    private final Tone tone = new Tone();
    private boolean toneOn;
    private Vibrator vib;
    private AudioManager am;
    private AudioFocusRequest focus;
    private int restoreVolume = -1;
    private PowerManager.WakeLock cpu;
    private final Handler h = new Handler();

    // ---------- entry points ----------

    /** Keep the CPU awake from the alarm broadcast until the service holds its own lock (or 60 s). */
    static synchronized void holdBridge(Context c) {
        if (bridge == null) {
            bridge = ((PowerManager) c.getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "repunkt.alarms:bridge");
            bridge.setReferenceCounted(false);
        }
        bridge.acquire(60_000);
    }

    static synchronized void dropBridge() {
        if (bridge != null && bridge.isHeld()) bridge.release();
    }

    static void ring(Context c, JSONObject ev) {
        outcome = "";
        c.startForegroundService(new Intent(c, RingService.class).setAction("ring").putExtra("event", ev.toString()));
    }

    static boolean ringing() { RingService s = I; return s != null && s.ev != null; }

    // ---------- lifecycle ----------

    @Override public void onCreate() {
        super.onCreate();
        I = this;
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        cpu = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "repunkt.alarms:ring");
        cpu.setReferenceCounted(false);
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        // A foreground service must say so within a few seconds, whatever happens next.
        startForeground(NOTE, note(ev));
        JSONObject e = null;
        try { if (i != null && "ring".equals(i.getAction())) e = new JSONObject(i.getStringExtra("event")); } catch (Exception ignored) { }
        // restarted after the system killed us mid-ring: ring again, unless that ring is long over
        if (e != null && (flags & START_FLAG_REDELIVERY) != 0
                && e.optLong("at") < System.currentTimeMillis() - Store.GRACE - AUTO_SILENCE_MS) e = null;
        if (e == null) { if (ev == null) quit(); return START_NOT_STICKY; }
        if (ev != null) silence();   // a new ring replaces the one still going
        ev = e;
        started = SystemClock.elapsedRealtime();
        cpu.acquire(AUTO_SILENCE_MS + 5 * 60_000);
        dropBridge();
        Log.i(Store.TAG, "ringing " + ev);
        startForeground(NOTE, note(ev));
        wakeScreen();
        startActivity(new Intent(this, RingActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION));
        sound();
        if (ev.optBoolean("vibrate", true) && vib != null && vib.hasVibrator())
            vib.vibrate(VibrationEffect.createWaveform(new long[]{0, 600, 600}, 0), ALARM);
        h.post(tick);
        h.postDelayed(watchdog, WATCHDOG_MS);
        return START_REDELIVER_INTENT;
    }

    @Override public void onDestroy() {
        silence();
        if (cpu.isHeld()) cpu.release();
        dropBridge();
        I = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    // ---------- what the user (or the clock) does ----------

    /** Ring again in `minutes` (<= 0: the alarm's own snooze length). */
    void snooze(int minutes, boolean auto) {
        if (ev == null) return;
        if (minutes <= 0) minutes = Math.max(1, ev.optInt("snooze", 9));
        long at = System.currentTimeMillis() + minutes * 60_000L;
        String kind = ev.optString("kind", "alarm");
        Store s = Store.get(this);
        s.addPending(at, "alarm".equals(kind) ? "snooze" : kind, ev.optString("label"), ev.optString("sound"),
            ev.optBoolean("vibrate", true), ev.optInt("snooze", 9), ev.optInt("alarm", -1), auto ? 1 : 0);
        s.schedule();
        outcome = "Snoozed until " + clock(at);
        Log.i(Store.TAG, outcome + (auto ? " (no answer)" : ""));
        quit();
    }

    void dismiss() {
        if (ev == null) return;
        outcome = "Stopped";
        Log.i(Store.TAG, "dismissed");
        quit();
    }

    static String clock(long t) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(t);
        return Alarm.clock(c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE));
    }

    private void quit() {
        silence();
        ev = null;
        if (cpu.isHeld()) cpu.release();
        stopForeground(true);
        stopSelf();
    }

    // ---------- sound ----------

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (ev == null) return;
            long t = SystemClock.elapsedRealtime() - started;
            if (t >= AUTO_SILENCE_MS) {
                // nobody there: snooze once, then give up
                if (ev.optInt("auto") == 0) snooze(0, true); else { outcome = "Stopped (no answer)"; quit(); }
                return;
            }
            float v = START_VOLUME + (1 - START_VOLUME) * Math.min(1f, t / (float) RAMP_MS);
            try { if (mp != null) mp.setVolume(v, v); } catch (Exception ignored) { }
            if (toneOn) tone.volume(v);
            h.postDelayed(this, 1000);
        }
    };

    private final Runnable watchdog = () -> {
        if (ev == null || toneOn) return;
        boolean ok = false;
        try { ok = mp != null && mp.isPlaying(); } catch (Exception ignored) { }
        if (!ok) { Log.w(Store.TAG, "ringtone not playing after 3 s"); fallback(); }
    };

    private void sound() {
        // A ring nobody can hear is the worst case: lift a muted alarm stream for the duration.
        try {
            int v = am.getStreamVolume(AudioManager.STREAM_ALARM);
            if (v == 0) {
                restoreVolume = v;
                am.setStreamVolume(AudioManager.STREAM_ALARM, Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_ALARM) / 2), 0);
            }
        } catch (Exception e) { Log.w(Store.TAG, "cannot read/set alarm volume", e); }
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(ALARM).build();
        try { am.requestAudioFocus(focus); } catch (Exception ignored) { }

        String chosen = ev.optString("sound", "");
        if (!chosen.isEmpty() && play(Uri.parse(chosen))) return;
        Uri d = defaultSound(this);
        if (d != null && play(d)) return;
        fallback();
    }

    private boolean play(Uri u) {
        try {
            MediaPlayer p = new MediaPlayer();
            p.setAudioAttributes(ALARM);
            p.setDataSource(this, u);
            p.setLooping(true);
            p.setOnErrorListener((m, what, extra) -> { Log.w(Store.TAG, "ringtone error " + what); fallback(); return true; });
            p.prepare();
            p.setVolume(START_VOLUME, START_VOLUME);
            p.start();
            mp = p;
            Log.i(Store.TAG, "playing " + u);
            return true;
        } catch (Exception e) {
            Log.w(Store.TAG, "cannot play " + u, e);
            return false;
        }
    }

    private void fallback() {
        if (ev == null || toneOn) return;
        releasePlayer();
        toneOn = true;
        float t = (SystemClock.elapsedRealtime() - started) / (float) RAMP_MS;
        tone.start(START_VOLUME + (1 - START_VOLUME) * Math.min(1f, t));
    }

    /** The system's default alarm sound, or else the first alarm sound there is; null if none can be read. */
    static Uri defaultSound(Context c) {
        try {
            Uri u = RingtoneManager.getActualDefaultRingtoneUri(c, RingtoneManager.TYPE_ALARM);
            if (u != null) return u;
        } catch (Exception ignored) { }
        try {
            RingtoneManager rm = new RingtoneManager(c);
            rm.setType(RingtoneManager.TYPE_ALARM);
            Cursor cur = rm.getCursor();
            if (cur != null && cur.moveToFirst()) return rm.getRingtoneUri(0);
        } catch (Exception ignored) { }
        return null;
    }

    private void releasePlayer() {
        try { if (mp != null) { mp.stop(); } } catch (Exception ignored) { }
        try { if (mp != null) { mp.release(); } } catch (Exception ignored) { }
        mp = null;
    }

    /** Stop sound and vibration, give back focus and volume. */
    private void silence() {
        h.removeCallbacks(tick);
        h.removeCallbacks(watchdog);
        releasePlayer();
        tone.release();
        toneOn = false;
        try { if (vib != null) vib.cancel(); } catch (Exception ignored) { }
        try { if (focus != null) am.abandonAudioFocusRequest(focus); } catch (Exception ignored) { }
        focus = null;
        if (restoreVolume >= 0) {
            try { am.setStreamVolume(AudioManager.STREAM_ALARM, restoreVolume, 0); } catch (Exception ignored) { }
            restoreVolume = -1;
        }
    }

    // ---------- screen and notification ----------

    @SuppressWarnings("deprecation")
    private void wakeScreen() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP
                | PowerManager.ON_AFTER_RELEASE, "repunkt.alarms:screen").acquire(10_000);
        } catch (Exception ignored) { }
    }

    private Notification note(JSONObject e) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel("ringing") == null) {
            NotificationChannel ch = new NotificationChannel("ringing", "Ringing alarm", NotificationManager.IMPORTANCE_HIGH);
            ch.setSound(null, null);       // the service plays the sound itself
            ch.enableVibration(false);
            ch.setShowBadge(false);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        }
        PendingIntent screen = PendingIntent.getActivity(this, 2, new Intent(this, RingActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION), PendingIntent.FLAG_UPDATE_CURRENT);
        String label = e == null ? "" : e.optString("label");
        String title = label.isEmpty() ? (e != null && "timer".equals(e.optString("kind")) ? "Timer" : "Alarm") : label;
        return new Notification.Builder(this, "ringing")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText("Punkt: snooze · hold #: stop")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .setOngoing(true)
            .setShowWhen(false)
            .build();
    }
}
