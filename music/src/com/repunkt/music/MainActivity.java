package com.repunkt.music;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import com.repunkt.ui.Ui;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Music: local albums, audiobooks and internet radio, in the MP02 menu style.
 *
 * Lists: up/down move, Punkt opens, Back goes up one level.
 * Music is browsed as it sits on disk: album → CD → tracks. A folder with sub-folders also offers
 * "Play all" and "Shuffle all". Picking a track plays that folder from there on.
 *
 * Player: Punkt/5 play-pause, up/down volume, 8 sleep timer, Back returns to the list.
 *   music      4/6 previous/next track, # shuffle on/off
 *   audiobook  4/6 30 s back/forward, 1/3 previous/next part, 7/9 slower/faster
 */
public class MainActivity extends Activity {
    static final int HOME = 0, MUSIC = 1, BOOKS = 2, RADIO = 3, PLAYER = 4, PIRATES = 5;

    int screen = HOME, before = HOME;
    final int[] sel = new int[6];
    float k;
    AudioManager am;
    Ui.Rows rows;
    Player player;
    final Handler h = new Handler();
    final ExecutorService io = Executors.newSingleThreadExecutor();

    Library.Folder library;                       // null until scanned
    final List<Library.Folder> path = new ArrayList<>(); // folders opened below Music/
    final List<Integer> pathSel = new ArrayList<>();      // selection in each parent
    List<Library.Queue> books = new ArrayList<>(), stations = new ArrayList<>();
    boolean scanned;
    List<Library.Queue> pirates;   // null while fetching
    String piratesError;
    int piratesRun;               // ignore answers of older fetches

    boolean bound;
    int tries;
    Runnable pending; // action waiting for the service to come up
    final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            if (pending != null) { Runnable r = pending; pending = null; r.run(); }
            refresh();
        }
        @Override public void onServiceDisconnected(ComponentName n) { }
    };

    final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (screen == PLAYER) player.invalidate();
            h.postDelayed(this, 1000);
        }
    };

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        k = Ui.scale(this);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        rows = new Ui.Rows(this);
        player = new Player(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(rows);
        root.addView(player);
        setContentView(root);
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        show(getIntent().getBooleanExtra("player", false) ? PLAYER : HOME);
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) { scan(); }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.getBooleanExtra("player", false) && PlayerService.I != null && PlayerService.I.q != null) show(PLAYER);
    }

    @Override protected void onStart() {
        super.onStart();
        bind();
    }

    @Override protected void onStop() {
        super.onStop();
        if (bound) { unbindService(conn); bound = false; }
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        scan();
        refresh();
        h.post(ticker);
    }

    @Override protected void onPause() {
        super.onPause();
        h.removeCallbacksAndMessages(null);
    }

    @Override protected void onDestroy() { io.shutdownNow(); super.onDestroy(); }

    void bind() { if (!bound) bound = bindService(new Intent(this, PlayerService.class), conn, BIND_AUTO_CREATE); }

    /** Run r with the player service; if it is still starting, run it once it is connected. */
    void withService(Runnable r) {
        if (PlayerService.I != null) { r.run(); return; }
        pending = r;
        bind();
        rows.status(getString(R.string.loading));
    }

    /** Read the folders in the background (a few hundred files: quick), then redraw. */
    void scan() {
        try {
            io.execute(() -> {
                Library.Folder m = Library.music();
                List<Library.Queue> b = Library.books(), s = Library.stations();
                runOnUiThread(() -> {
                    library = m;
                    books = b;
                    stations = s;
                    scanned = true;
                    reattach();
                    refresh();
                });
            });
        } catch (Exception ignored) { } // after onDestroy
    }

    /** After a rescan, point the open folder path at the fresh tree (drop levels that vanished). */
    void reattach() {
        Library.Folder cur = library;
        for (int i = 0; i < path.size(); i++) {
            Library.Folder hit = null;
            for (Library.Folder f : cur.folders) if (f.dir.equals(path.get(i).dir)) hit = f;
            if (hit == null) {
                while (path.size() > i) { path.remove(path.size() - 1); pathSel.remove(pathSel.size() - 1); }
                break;
            }
            path.set(i, hit);
            cur = hit;
        }
    }

    Library.Folder folder() { return path.isEmpty() ? library : path.get(path.size() - 1); }

    // ---------- lists ----------

    List<Ui.Item> items() {
        List<Ui.Item> r = new ArrayList<>();
        switch (screen) {
            case HOME: {
                PlayerService s = PlayerService.I;
                String last = s != null && s.q != null ? (s.q.book() ? s.q.title : s.name()) : PlayerService.lastTitle(this);
                if (last != null) r.add(new Ui.Item(getString(R.string.continue_), last, "continue"));
                r.add(new Ui.Item(getString(R.string.music), library == null ? null : count(library), "music"));
                r.add(new Ui.Item(getString(R.string.audiobooks), books.isEmpty() ? null : getString(R.string.n_books, books.size()), "books"));
                r.add(new Ui.Item(getString(R.string.radio), stations.isEmpty() ? null : getString(R.string.n_stations, stations.size()), "radio"));
                break;
            }
            case MUSIC: {
                Library.Folder f = folder();
                if (f == null) { r.add(new Ui.Item(getString(R.string.loading))); break; }
                if (f.total == 0) { r.add(new Ui.Item(getString(R.string.empty_music), getString(R.string.empty_music_sub), null)); break; }
                if (!f.folders.isEmpty() && f.total > 1) {
                    r.add(new Ui.Item(getString(R.string.play_all), getString(R.string.n_tracks, f.total), "all"));
                    r.add(new Ui.Item(getString(R.string.shuffle_all), getString(R.string.n_tracks, f.total), "shuffle"));
                }
                // Siblings that all start the same ("The Ultimate Collection …") are shown by what differs
                int common = Library.commonPrefix(f.folders);
                for (Library.Folder sub : f.folders) {
                    String shortName = sub.name.substring(common);
                    String second = count(sub);
                    r.add(new Ui.Item(shortName, common > 0 ? sub.name + " · " + second : second, sub));
                }
                int first = f.total - f.tracks.size(); // loose tracks come after the sub-folders in the queue
                for (int i = 0; i < f.tracks.size(); i++) {
                    String[] st = Library.songAndArtist(Library.trackName(f.tracks.get(i).getName()));
                    r.add(new Ui.Item(st[0], st[1], first + i));
                }
                break;
            }
            case BOOKS: {
                PlayerService s = PlayerService.I;
                for (Library.Queue b : books) r.add(new Ui.Item(b.title, bookState(s, b), b));
                if (r.isEmpty()) r.add(new Ui.Item(getString(scanned ? R.string.empty_books : R.string.loading), scanned ? getString(R.string.empty_books_sub) : null, null));
                break;
            }
            case RADIO:
                r.add(new Ui.Item(getString(R.string.pirates), getString(R.string.pirates_sub), "pirates"));
                for (Library.Queue q : stations) r.add(new Ui.Item(q.title, getString(R.string.live), q));
                break;
            case PIRATES:
                if (pirates == null && piratesError == null) { r.add(new Ui.Item(getString(R.string.loading))); break; }
                if (pirates == null) { r.add(new Ui.Item(getString(R.string.pirates_failed), piratesError, "retry")); break; }
                for (Library.Queue q : pirates) r.add(new Ui.Item(q.title, q.names[0], q));
                if (r.isEmpty()) r.add(new Ui.Item(getString(R.string.pirates_none), getString(R.string.pirates_none_sub), "retry"));
                break;
        }
        return r;
    }

    /** "5 albums", "5 folders" or "20 tracks", for a folder's second line. */
    String count(Library.Folder f) {
        if (f.folders.isEmpty()) return getString(R.string.n_tracks, f.total);
        boolean discs = true;
        for (Library.Folder sub : f.folders) if (!sub.name.matches("(?i)(cd|disc|disk)\\s*\\d+.*")) discs = false;
        int what = discs ? R.string.n_discs : f == library ? R.string.n_albums : R.string.n_folders;
        return getString(what, f.folders.size()) + " · " + getString(R.string.n_tracks, f.total);
    }

    String bookState(PlayerService s, Library.Queue b) {
        if (s == null) return null;
        if (s.done(b.key) && s.bookmark(b.key) == null) return getString(R.string.finished);
        long[] p = s.bookmark(b.key);
        if (p == null) return b.paths.length > 1 ? getString(R.string.n_tracks, b.paths.length) : null;
        return b.paths.length > 1 ? getString(R.string.part_at, (int) p[0] + 1, b.paths.length, Library.clock(p[1]))
                                  : getString(R.string.at, Library.clock(p[1]));
    }

    void refresh() {
        if (screen == PLAYER) { player.invalidate(); return; }
        rows.set(items(), sel[screen]);
    }

    void show(int s) {
        if (screen != PLAYER) sel[screen] = rows.selected();
        if (s == PLAYER && screen != PLAYER) before = screen;
        screen = s;
        boolean p = s == PLAYER;
        rows.setVisibility(p ? View.GONE : View.VISIBLE);
        player.setVisibility(p ? View.VISIBLE : View.GONE);
        rows.hint = s == PIRATES ? getString(R.string.hint_reload) : "";
        refresh();
    }

    /** Live list: fetched every time the screen opens (stations come and go), never cached. */
    void fetchPirates() {
        final int run = ++piratesRun;
        pirates = null;
        piratesError = null;
        sel[PIRATES] = 0;
        refresh();
        new Thread(() -> {
            List<Library.Queue> got = null;
            String err = null;
            try { got = Library.pirates(); } catch (Exception e) { err = getString(R.string.no_connection); }
            final List<Library.Queue> g = got;
            final String e = err;
            runOnUiThread(() -> {
                if (run != piratesRun) return;
                pirates = g;
                piratesError = e;
                if (screen == PIRATES) refresh();
            });
        }).start();
    }

    void openFolder(Library.Folder f) {
        pathSel.add(rows.selected());
        path.add(f);
        sel[MUSIC] = 0;
        rows.set(items(), 0);
    }

    boolean upFolder() {
        if (path.isEmpty()) return false;
        path.remove(path.size() - 1);
        int s = pathSel.remove(pathSel.size() - 1);
        sel[MUSIC] = s;
        rows.set(items(), s);
        return true;
    }

    void play(Library.Queue q, int start, boolean shuffle) {
        withService(() -> {
            PlayerService s = PlayerService.I;
            if (s.isCurrent(q) && !shuffle && q.kind != Library.KIND_MUSIC) { if (!s.playing()) s.play(); }
            else s.open(q, start, 0, shuffle);
            show(PLAYER);
        });
    }

    static Library.Queue fresh(Library.Queue q) {
        Library.Queue c = new Library.Queue();
        c.kind = q.kind; c.key = q.key; c.title = q.title;
        c.paths = q.paths.clone(); c.names = q.names.clone();
        return c;
    }

    void choose() {
        Ui.Item it = rows.current();
        if (it == null || it.tag == null) return;
        Object t = it.tag;
        switch (screen) {
            case HOME:
                if ("continue".equals(t)) withService(() -> { if (PlayerService.I.resumeLast()) show(PLAYER); });
                else if ("music".equals(t)) { path.clear(); pathSel.clear(); sel[MUSIC] = 0; show(MUSIC); }
                else if ("books".equals(t)) show(BOOKS);
                else if ("radio".equals(t)) show(RADIO);
                break;
            case MUSIC: {
                Library.Folder f = folder();
                if (t instanceof Library.Folder) openFolder((Library.Folder) t);
                else if ("all".equals(t)) play(Library.queue(f), 0, false);
                else if ("shuffle".equals(t)) play(Library.queue(f), (int) (Math.random() * f.total), true);
                else if (t instanceof Integer) play(Library.queue(f), (Integer) t, false);
                break;
            }
            case RADIO:
                if ("pirates".equals(t)) { show(PIRATES); fetchPirates(); }
                else if (t instanceof Library.Queue) play((Library.Queue) t, 0, false);
                break;
            case PIRATES:
                if ("retry".equals(t)) fetchPirates();
                else if (t instanceof Library.Queue) play(fresh((Library.Queue) t), 0, false);
                break;
            case BOOKS:
                if (t instanceof Library.Queue) play((Library.Queue) t, 0, false);
                break;
        }
    }

    // ---------- keys ----------

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (screen == PLAYER) return playerKey(code) || super.onKeyDown(code, e);
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: rows.move(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: rows.move(1); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: choose(); return true;
            case KeyEvent.KEYCODE_STAR: if (screen == PIRATES) fetchPirates(); return true;
            case KeyEvent.KEYCODE_BACK:
                if (screen == HOME) return super.onKeyDown(code, e);
                if (screen == MUSIC && upFolder()) return true;
                show(screen == PIRATES ? RADIO : HOME);
                return true;
        }
        return super.onKeyDown(code, e);
    }

    boolean playerKey(int code) {
        PlayerService s = PlayerService.I;
        if (code == KeyEvent.KEYCODE_BACK) { show(before == PLAYER ? HOME : before); return true; }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                code == KeyEvent.KEYCODE_DPAD_UP ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
            return true;
        }
        if (s == null || s.q == null) return false;
        boolean book = s.q.book();
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_5: s.toggle(); break;
            case KeyEvent.KEYCODE_4: if (book) s.seek(-30000); else s.skip(-1); break;
            case KeyEvent.KEYCODE_6: if (book) s.seek(30000); else s.skip(1); break;
            case KeyEvent.KEYCODE_1: if (book) s.skip(-1); else return false; break;
            case KeyEvent.KEYCODE_3: if (book) s.skip(1); else return false; break;
            case KeyEvent.KEYCODE_7: s.speed(-0.1f); break;
            case KeyEvent.KEYCODE_9: s.speed(0.1f); break;
            case KeyEvent.KEYCODE_8: s.sleepNext(); break;
            case KeyEvent.KEYCODE_POUND: s.setShuffle(!s.shuffled); break;
            default: return false;
        }
        player.invalidate();
        return true;
    }

    // ---------- player screen ----------

    /** Small context line on top, the track in large type, elapsed time, a thin progress line, state below. */
    final class Player extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        Player(Context c) {
            super(c);
            setDefaultFocusHighlightEnabled(false);
            p.setTypeface(Ui.FONT);
        }

        void text(Canvas c, String s, float x, float y, float size, int colour) {
            p.setTextSize(size * k);
            p.setColor(colour);
            c.drawText(Ui.fit(p, s, getWidth() - x - 6), x, y, p);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Ui.BG);
            PlayerService s = PlayerService.I;
            if (s == null || s.q == null) {
                text(c, getString(R.string.nothing_playing), Ui.ROW_X, 120 * k, Ui.ROW_T, Ui.DIM);
                return;
            }
            float w = getWidth();
            Library.Queue q = s.q;

            // top line: where this comes from, and the position in the queue
            String top, title, artist = null;
            if (q.live()) {
                top = q.key.startsWith("pirate:") ? getString(R.string.pirates) : getString(R.string.radio);
                title = q.title;
                if (q.key.startsWith("pirate:")) artist = q.names[0].replaceFirst(" · \\d+ listeners?$", "");
            }
            else {
                String where = q.book() ? q.title : Library.where(s.path());
                String n = (s.at + 1) + "/" + q.paths.length;
                top = q.paths.length > 1 ? n + "  " + where : where;
                title = s.name();
                if (!q.book()) {
                    String[] st = Library.songAndArtist(title);
                    if (st[1] != null) { title = st[0]; artist = st[1]; }
                }
            }
            // title on up to two lines; if it needs both, the artist moves up into the top line
            float tw = w - Ui.ROW_X - 6;
            p.setTextSize(26 * k);
            int cut = p.breakText(title, true, tw, null);
            if (artist != null && cut < title.length()) { top = (s.at + 1) + "/" + q.paths.length + "  " + artist; artist = null; }
            text(c, top, Ui.ROW_X, 28 * k, 18, Ui.DIM);
            if (cut < title.length()) {
                int sp = title.lastIndexOf(' ', cut);
                if (sp > cut / 3) cut = sp;
                text(c, title.substring(0, cut).trim(), Ui.ROW_X, 62 * k, 26, Ui.FG);
                text(c, title.substring(cut).trim(), Ui.ROW_X, 92 * k, 26, Ui.FG);
            } else {
                text(c, title, Ui.ROW_X, 62 * k, 26, Ui.FG);
                if (artist != null) text(c, artist, Ui.ROW_X, 90 * k, 20, Ui.DIM);
            }

            // time
            long cur = s.position(), dur = s.duration();
            String state = !s.error.isEmpty() ? s.error : s.loading() ? getString(R.string.loading) : null;
            if (state != null) text(c, state, Ui.FOCUS_X, 146 * k, Ui.ROW_T, Ui.FG);
            else text(c, q.live() ? getString(R.string.live) : Library.clock(cur), Ui.FOCUS_X, 146 * k, Ui.FOCUS_T, Ui.FG);
            if (dur > 0 && !q.live()) {
                String rest = "−" + Library.clock(dur - cur);
                p.setTextSize(Ui.ROW_T * k);
                text(c, rest, w - 8 - p.measureText(rest), 146 * k, Ui.ROW_T, Ui.DIM);
            }
            float x0 = Ui.ROW_X, bw = w - 2 * Ui.ROW_X, y = 164 * k;
            p.setColor(Ui.FAINT);
            c.drawRect(x0, y, x0 + bw, y + 1, p);
            if (dur > 0 && !q.live()) { p.setColor(Ui.FG); c.drawRect(x0, y - 1, x0 + bw * cur / dur, y + 2, p); }

            // state line
            StringBuilder b = new StringBuilder(getString(s.playing() ? R.string.playing : R.string.paused));
            if (s.shuffled) b.append(" · ").append(getString(R.string.shuffle));
            if (q.book() && s.speed != 1f) b.append(" · ").append(s.speedLabel());
            if (s.sleepAt > 0) b.append(" · ").append(getString(R.string.sleep, (int) Math.max(1, (s.sleepAt - System.currentTimeMillis() + 59999) / 60000)));
            text(c, b.toString(), Ui.ROW_X, 196 * k, 20, Ui.DIM);

            // key hint
            int hint = q.live() ? R.string.hint_player_radio : q.book() ? R.string.hint_player_book : R.string.hint_player_music;
            String hs = getString(hint);
            p.setTextSize(14 * k);
            p.setColor(Ui.DIM);
            float hw = p.measureText(hs);
            c.drawText(Ui.fit(p, hs, w - 10), Math.max(5, (w - hw) / 2), getHeight() - 5 * k, p);
        }
    }
}
