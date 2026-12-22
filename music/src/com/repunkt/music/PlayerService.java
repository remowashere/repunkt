package com.repunkt.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Plays one Queue at a time in the background.
 *
 * Lifecycle: the screen binds to this service while it is visible. Once playback starts the service
 * starts itself and goes to the foreground; after a pause it drops back to an ordinary service that
 * Android may stop — the position is saved, so "Continue" picks up from there.
 *
 * MP02 quirk: the device has a single compress-offload output, and an offload output that is reopened
 * on a track change stays silent. We keep that output occupied with a silent, looping, muted player
 * ("holder"), which pushes real playback onto the normal PCM path, where track changes work. The CPU
 * therefore stays awake while playing (wake lock held through MediaPlayer.setWakeMode).
 */
public class PlayerService extends Service {
    static volatile PlayerService I;

    static final int[] SLEEP_STEPS = {0, 15, 30, 45, 60, 90};

    Library.Queue q;
    int[] order;      // play order: order[at] = index into q.paths
    int at;           // position in order
    boolean shuffled;
    float speed = 1f; // audiobooks only
    int sleepStep;
    long sleepAt;
    String error = "";

    private MediaPlayer mp, holder;
    private boolean prepared, want, resumeOnGain, noisyOn;
    private SharedPreferences prefs;
    private AudioManager am;
    private AudioFocusRequest focus;
    private MediaSession session;
    private WifiManager.WifiLock wifi;
    private final Handler h = new Handler();
    private final IBinder binder = new Binder();

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { pause(); } // headphones pulled
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) { sleepAt = 0; sleepStep = 0; pause(); }
            if (playing()) save();
            h.postDelayed(this, 5000);
        }
    };

    // ---------- lifecycle ----------

    @Override public void onCreate() {
        super.onCreate();
        I = this;
        prefs = getSharedPreferences("player", MODE_PRIVATE);
        speed = prefs.getFloat("speed", 1f);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs(AudioAttributes.CONTENT_TYPE_MUSIC))
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(c -> {
                if (c == AudioManager.AUDIOFOCUS_LOSS) pause();
                else if (c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) interrupt();
                else if (c == AudioManager.AUDIOFOCUS_GAIN && resumeOnGain) { resumeOnGain = false; play(); }
            }).build();
        session = new MediaSession(this, "repunkt-music");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { skip(1); }
            @Override public void onSkipToPrevious() { skip(-1); }
            @Override public void onFastForward() { seek(30000); }
            @Override public void onRewind() { seek(-30000); }
        });
        wifi = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createWifiLock(WifiManager.WIFI_MODE_FULL, "repunkt-music");
        wifi.setReferenceCounted(false);
        startHolder();
        h.postDelayed(tick, 5000);
    }

    @Override public int onStartCommand(Intent i, int flags, int id) { return START_NOT_STICKY; }
    @Override public IBinder onBind(Intent i) { return binder; }

    @Override public void onDestroy() {
        save();
        h.removeCallbacksAndMessages(null);
        releasePlayer();
        am.abandonAudioFocusRequest(focus);
        session.release();
        if (noisyOn) { try { unregisterReceiver(noisy); } catch (Exception ignored) { } noisyOn = false; }
        stopForeground(true);
        if (holder != null) { try { holder.release(); } catch (Exception ignored) { } holder = null; }
        I = null;
        super.onDestroy();
    }

    private static AudioAttributes attrs(int content) {
        return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(content).build();
    }

    /** The silent offload "holder" — see the class comment. */
    private void startHolder() {
        try {
            holder = new MediaPlayer();
            holder.setAudioAttributes(attrs(AudioAttributes.CONTENT_TYPE_MUSIC));
            AssetFileDescriptor fd = getResources().openRawResourceFd(R.raw.silence);
            holder.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
            fd.close();
            holder.setLooping(true);
            holder.setVolume(0f, 0f);
            holder.setOnPreparedListener(m -> { try { m.start(); } catch (Exception ignored) { } });
            holder.prepareAsync();
        } catch (Exception ignored) { }
    }

    // ---------- what to play ----------

    int track() { return q == null || order == null ? 0 : order[at]; }
    String path() { return q.paths[track()]; }
    String name() { return q.names[track()]; }

    /**
     * Start a queue at track index `start`, `ms` into it. Music and radio play exactly from there;
     * an audiobook continues from its own saved position when started at 0/0.
     */
    void open(Library.Queue nq, int start, long ms, boolean shuffle) {
        save();
        q = nq;
        shuffled = false;
        identity(start);
        if (q.book() && start == 0 && ms == 0) {
            long[] p = bookmark(q.key);
            if (p != null && p[0] < q.paths.length) { at = (int) p[0]; ms = p[1]; }
        }
        if (shuffle && q.paths.length > 1) setShuffle(true);
        rememberLast();
        load(ms, true);
    }

    boolean isCurrent(Library.Queue other) { return q != null && other != null && q.key.equals(other.key); }

    private void identity(int start) {
        order = new int[q.paths.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        at = Math.max(0, Math.min(start, order.length - 1));
    }

    /** Shuffle on: current track stays, the rest follows in random order. Off: back to disc order. */
    void setShuffle(boolean on) {
        if (q == null || q.kind != Library.KIND_MUSIC) return;
        int cur = track();
        if (on) {
            List<Integer> rest = new ArrayList<>();
            for (int i = 0; i < q.paths.length; i++) if (i != cur) rest.add(i);
            Collections.shuffle(rest, new Random());
            order[0] = cur;
            for (int i = 0; i < rest.size(); i++) order[i + 1] = rest.get(i);
            at = 0;
        } else identity(cur);
        shuffled = on;
        rememberLast();
    }

    private void load(long ms, boolean play) {
        releasePlayer();
        prepared = false;
        want = play;
        error = "";
        mp = new MediaPlayer();
        mp.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        mp.setAudioAttributes(attrs(q.book() ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MUSIC));
        final long startMs = ms;
        mp.setOnPreparedListener(m -> {
            prepared = true;
            if (startMs < 0) m.seekTo(Math.max(0, m.getDuration() + (int) startMs));
            else if (startMs > 0 && startMs < m.getDuration() - 2000) m.seekTo((int) startMs);
            if (want) play();
            state();
        });
        mp.setOnCompletionListener(m -> finished());
        mp.setOnErrorListener((m, what, extra) -> {
            // Piraten.FM serves both MP3 (starts faster here, tried first) and AAC: fall back once
            String u = q.paths[track()];
            if (q.live() && u.endsWith("/listen/mp3")) {
                q.paths[track()] = u.substring(0, u.length() - 3) + "aac";
                load(0, true);
                return true;
            }
            error = getString(R.string.error, what);
            prepared = false; want = false;
            stopped();
            return true;
        });
        try {
            mp.setDataSource(path());
            if (q.live() && play) wifi.acquire();
            mp.prepareAsync();
        } catch (Exception e) {
            error = getString(R.string.unreadable);
        }
        state();
    }

    private void finished() {
        if (q.live()) { error = getString(R.string.station_lost); want = false; stopped(); return; }
        if (at + 1 < order.length) { at++; rememberLast(); load(0, true); return; }
        if (q.book()) prefs.edit().remove("book_" + q.key).putBoolean("done_" + q.key, true).apply();
        at = 0; // album done: next Punkt starts it again from the top
        rememberLast();
        prefs.edit().putLong("last_ms", 0).apply();
        want = false;
        releasePlayer();
        stopped();
    }

    /** Playback ended (end of queue or error): give up focus, headphone receiver and media session. */
    private void stopped() {
        resumeOnGain = false;
        am.abandonAudioFocusRequest(focus);
        if (noisyOn) { try { unregisterReceiver(noisy); } catch (Exception ignored) { } noisyOn = false; }
        session.setActive(false);
        background();
        state();
    }

    // ---------- controls ----------

    void play() {
        if (q == null) return;
        if (mp == null) { load(q.live() ? 0 : savedMs(), true); return; }
        want = true;
        if (!prepared) return;
        resumeOnGain = false;
        if (am.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { want = false; state(); return; }
        if (q.book() && speed != 1f) try { mp.setPlaybackParams(new PlaybackParams().setSpeed(speed)); } catch (Exception ignored) { }
        if (q.live()) wifi.acquire();
        mp.start();
        if (!noisyOn) { registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); noisyOn = true; }
        session.setActive(true);
        try { startForegroundService(new Intent(this, PlayerService.class)); } catch (Exception ignored) { }
        startForeground(1, note());
        state();
    }

    void pause() {
        want = false;
        resumeOnGain = false;
        if (playing()) {
            mp.pause();
            if (q.book()) { // step back a little so the sentence is not cut
                long back = Math.max(0, mp.getCurrentPosition() - 3000);
                mp.seekTo((int) back);
                save(back);
            } else save();
        } else save();
        am.abandonAudioFocusRequest(focus);
        if (q != null && q.live()) releasePlayer(); // don't keep buffering a stream in the background
        if (wifi.isHeld()) wifi.release();
        background();
        state();
    }

    /** Call or announcement: hold, keep focus and foreground, resume on AUDIOFOCUS_GAIN. */
    private void interrupt() {
        if (!playing()) return;
        mp.pause();
        resumeOnGain = true;
        save();
        state();
    }

    void toggle() { if (playing()) pause(); else play(); }

    /** Next/previous track. Previous restarts the current track first if we are more than 3 s in. */
    void skip(int d) {
        if (q == null || q.live()) return;
        boolean go = want || playing();
        if (d < 0 && position() > 3000) { seekTo(0); return; }
        int n = at + d;
        if (n < 0 || n >= order.length) return;
        save();
        at = n;
        rememberLast();
        load(0, go);
    }

    void seek(long delta) {
        if (mp == null || !prepared || q.live()) return;
        long t = mp.getCurrentPosition() + delta;
        if (t < 0) {
            if (at > 0 && q.book()) { at--; rememberLast(); load(delta, want || playing()); return; } // back over a part boundary
            t = 0;
        }
        if (t >= mp.getDuration()) { if (at + 1 < order.length) { skip(1); return; } t = mp.getDuration() - 1000; }
        seekTo(t);
    }

    private void seekTo(long t) {
        if (mp == null || !prepared) return;
        mp.seekTo((int) t);
        save(t);
        state();
    }

    void speed(float d) {
        if (q == null || !q.book()) return;
        speed = Math.round(Math.max(0.5f, Math.min(2.5f, speed + d)) * 10f) / 10f;
        prefs.edit().putFloat("speed", speed).apply();
        if (playing()) try { mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(speed)); } catch (Exception ignored) { }
        state();
    }

    void sleepNext() {
        sleepStep = (sleepStep + 1) % SLEEP_STEPS.length;
        sleepAt = SLEEP_STEPS[sleepStep] == 0 ? 0 : System.currentTimeMillis() + SLEEP_STEPS[sleepStep] * 60000L;
        state();
    }

    // ---------- state ----------

    boolean playing() { try { return mp != null && prepared && mp.isPlaying(); } catch (Exception e) { return false; } }
    boolean loading() { return mp != null && !prepared && error.isEmpty(); }
    long position() { try { return mp != null && prepared ? mp.getCurrentPosition() : 0; } catch (Exception e) { return 0; } }
    long duration() { try { return mp != null && prepared ? mp.getDuration() : 0; } catch (Exception e) { return 0; } }

    private void save() { if (mp != null && prepared) save(position()); }

    private void save(long ms) {
        if (q == null || q.live()) return;
        SharedPreferences.Editor e = prefs.edit().putInt("last_at", at).putLong("last_ms", ms);
        if (q.book()) e.putString("book_" + q.key, track() + ":" + ms).remove("done_" + q.key);
        e.apply();
    }

    private long savedMs() { return prefs.getInt("last_at", -1) == at ? prefs.getLong("last_ms", 0) : 0; }

    long[] bookmark(String key) {
        String s = prefs.getString("book_" + key, null);
        if (s == null) return null;
        try { String[] p = s.split(":"); return new long[]{Long.parseLong(p[0]), Long.parseLong(p[1])}; }
        catch (Exception e) { return null; }
    }

    boolean done(String key) { return prefs.getBoolean("done_" + key, false); }

    /** Persist the whole queue (paths, names, order) so "Continue" works after the service was stopped. */
    private void rememberLast() {
        if (q == null) return;
        StringBuilder ord = new StringBuilder();
        for (int i : order) { if (ord.length() > 0) ord.append(','); ord.append(i); }
        prefs.edit()
            .putInt("last_kind", q.kind).putString("last_key", q.key).putString("last_title", q.title)
            .putString("last_paths", String.join("\n", q.paths)).putString("last_names", String.join("\n", q.names))
            .putString("last_order", ord.toString()).putBoolean("last_shuffled", shuffled)
            .putInt("last_at", at)
            .apply();
    }

    /** Title of what "Continue" would resume, or null. */
    static String lastTitle(Context c) {
        SharedPreferences p = c.getSharedPreferences("player", MODE_PRIVATE);
        if (!p.contains("last_key")) return null;
        String t = p.getString("last_title", null);
        if (t != null && p.getInt("last_kind", 0) != Library.KIND_MUSIC) return t;
        String[] names = p.getString("last_names", "").split("\n");
        int at = p.getInt("last_at", 0);
        String[] ord = p.getString("last_order", "").split(",");
        try { return names[Integer.parseInt(ord[at])]; } catch (Exception e) { return names[0]; }
    }

    /** Reload the last queue and play it from where it stopped. */
    boolean resumeLast() {
        if (q != null) { if (!playing()) toggle(); return true; }
        if (!prefs.contains("last_key")) return false;
        Library.Queue l = new Library.Queue();
        l.kind = prefs.getInt("last_kind", Library.KIND_MUSIC);
        l.key = prefs.getString("last_key", "");
        l.title = prefs.getString("last_title", null);
        l.paths = prefs.getString("last_paths", "").split("\n");
        l.names = prefs.getString("last_names", "").split("\n");
        if (l.paths.length == 0 || l.paths.length != l.names.length) return false;
        q = l;
        identity(0);
        String[] ord = prefs.getString("last_order", "").split(",");
        if (ord.length == order.length) {
            try { for (int i = 0; i < ord.length; i++) order[i] = Integer.parseInt(ord[i]); }
            catch (Exception e) { identity(0); }
        }
        shuffled = prefs.getBoolean("last_shuffled", false);
        at = Math.max(0, Math.min(prefs.getInt("last_at", 0), order.length - 1));
        load(l.live() ? 0 : prefs.getLong("last_ms", 0), true);
        return true;
    }

    private void releasePlayer() {
        if (mp != null) { try { mp.release(); } catch (Exception ignored) { } mp = null; }
        prepared = false;
        if (wifi.isHeld()) wifi.release();
    }

    /** Leave the foreground but keep a (dismissable) notification while something is loaded. */
    private void background() {
        stopForeground(false);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (q != null && mp != null) nm.notify(1, note()); else nm.cancel(1);
    }

    private void state() {
        session.setPlaybackState(new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND)
            .setState(playing() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, position(), q != null && q.book() ? speed : 1f)
            .build());
        if (playing()) ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(1, note());
    }

    private Notification note() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel("playback") == null) {
            NotificationChannel ch = new NotificationChannel("playback", getString(R.string.channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
            new Intent(this, MainActivity.class).putExtra("player", true), PendingIntent.FLAG_UPDATE_CURRENT);
        String title = q == null ? "" : q.live() ? q.title : name();
        String text = q == null ? "" : q.live() ? getString(R.string.live) : (q.title != null ? q.title : Library.where(path()));
        return new Notification.Builder(this, "playback")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText((playing() ? "" : getString(R.string.paused) + " · ") + text)
            .setContentIntent(open)
            .setOngoing(playing())
            .setShowWhen(false)
            .build();
    }

    String speedLabel() { return String.format(Locale.ROOT, "%.1f×", speed); }
}
