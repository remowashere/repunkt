package com.repunkt.chat;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.text.InputType;
import android.text.Layout;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Chat: Signal, Telegram & co. through our own Matrix gateway, in the style of the Messages app.
 *
 * List: conversations, newest on top, counter for unread. Dot opens.
 * Thread: up/down from message to message (top: load older), down out or # = write,
 * * = record voice message, Dot = actions (play, view image, reply). Back = list.
 * Write: Dot sends, Back keeps the draft.
 * Recording: Dot or * sends, Back discards.
 */
public class MainActivity extends Activity {
    static final int LIST = 0, THREAD = 1, WRITE = 2, MENU = 3, RECORD = 4, IMAGE = 5, EMPTY = 6;
    static final long MAX_RECORD = 2 * 60 * 1000;

    final ExecutorService bg = Executors.newSingleThreadExecutor();
    final Handler h = new Handler();
    Gateway gateway;
    Conversations convos;
    Bubbles thread;
    Ui.Rows list;
    Input input;
    TextView toast, notice, header;
    LinearLayout column, box;
    RecordView recordView;
    ImageView image;
    int mode = LIST;

    // State
    JSONArray rooms = new JSONArray();
    long version;
    String room, roomName = "", before; // open conversation, name, token for older messages
    final List<Bubbles.Bubble> messages = new ArrayList<>();
    final Map<String, String> drafts = new HashMap<>();
    boolean loadingOlder;
    volatile boolean visible;
    java.lang.Thread waiter;
    List<Runnable> actions = new ArrayList<>();

    // Recording / playback
    MediaRecorder rec;
    MediaPlayer play;
    File recFile;
    long recStart;
    String playingEvent;

    TextView text(float px, int color) {
        TextView t = new TextView(this);
        t.setTypeface(Ui.FONT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px * Ui.scale(this));
        t.setTextColor(color);
        return t;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        convos = new Conversations(this);
        thread = new Bubbles(this);
        list = new Ui.Rows(this);
        recordView = new RecordView();
        image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        input = new Input(this, getString(R.string.write_message));
        input.setHintTextColor(Ui.FAINT);
        input.setBackground(null);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.ROW_X - 4, 0, 5, 12);
        box.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Fixed header with the conversation name (does not scroll); a divider line beneath it.
        float sk = Ui.scale(this);
        header = text(18, Ui.FG);
        header.setSingleLine(true);
        header.setEllipsize(TextUtils.TruncateAt.END);
        header.setPadding((int) (10 * sk), (int) (5 * sk), (int) (8 * sk), (int) (5 * sk));
        View rule = new View(this);
        rule.setBackgroundColor(Ui.FAINT);
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, (int) sk)));
        column.addView(thread, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        column.addView(box, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        notice = text(20, Ui.DIM);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(16, 16, 16, 16);
        toast = text(16, Ui.DIM);
        toast.setGravity(Gravity.CENTER);
        toast.setPadding(5, 4, 5, 4);
        toast.setSingleLine(true);
        FrameLayout root = new FrameLayout(this);
        root.addView(convos);
        root.addView(column);
        root.addView(list);
        root.addView(recordView);
        root.addView(image);
        root.addView(notice, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(toast, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        setContentView(root);
        toast.setVisibility(View.GONE);
        String[] perms = {Manifest.permission.RECORD_AUDIO, Manifest.permission.WRITE_EXTERNAL_STORAGE};
        for (String pm : perms) if (checkSelfPermission(pm) != PackageManager.PERMISSION_GRANTED) { requestPermissions(perms, 1); break; }
        show(LIST);
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) { connect(); }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        toast.setBackgroundColor(Ui.BG);
        image.setBackgroundColor(Ui.BG);
        notice.setBackgroundColor(Ui.BG);
        visible = true;
        Notifier.appOpen = true;
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(Notifier.JOB);
        connect();
    }

    @Override protected void onPause() {
        super.onPause();
        visible = false;
        Notifier.appOpen = false;
        if (mode == WRITE && room != null) drafts.put(room, input.getText().toString());
        if (mode == RECORD) discardRecording();
        stopPlaying();
        if (waiter != null) waiter.interrupt();
        waiter = null;
    }

    @Override protected void onDestroy() { bg.shutdown(); super.onDestroy(); }

    /** Load credentials, fetch the list and wait for updates while visible. */
    void connect() {
        gateway = Gateway.load(this);
        Notifier.schedule(this);
        if (gateway == null) { show(EMPTY); notice.setText(getString(R.string.not_set_up, Gateway.FILE)); return; }
        if (mode == EMPTY) show(LIST);
        loadList();
        if (mode == THREAD || mode == WRITE) loadThread(false);
        if (waiter == null) {
            final Gateway g = gateway;
            waiter = new java.lang.Thread(() -> {
                long since = version;
                while (visible && !java.lang.Thread.currentThread().isInterrupted()) {
                    try {
                        long v = g.waitNext(since, 50);
                        if (v != since) {
                            since = v;
                            runOnUiThread(() -> { loadList(); if (mode == THREAD) loadThread(false); });
                        }
                    } catch (Exception e) {
                        try { java.lang.Thread.sleep(15000); } catch (InterruptedException x) { return; }
                    }
                }
            });
            waiter.start();
        }
    }

    void show(int m) {
        mode = m;
        boolean writing = m == WRITE;
        convos.setVisibility(m == LIST ? View.VISIBLE : View.GONE);
        column.setVisibility(m == THREAD || writing ? View.VISIBLE : View.GONE);
        box.setVisibility(writing ? View.VISIBLE : View.GONE);
        list.setVisibility(m == MENU ? View.VISIBLE : View.GONE);
        recordView.setVisibility(m == RECORD ? View.VISIBLE : View.GONE);
        image.setVisibility(m == IMAGE ? View.VISIBLE : View.GONE);
        notice.setVisibility(m == EMPTY ? View.VISIBLE : View.GONE);
        // Outside the reply field the keyboard must not keep a connection to the (hidden) field: otherwise
        // the MP02 keyboard intercepts * (special characters) before the app sees the key.
        android.view.inputmethod.InputMethodManager imm =
            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        input.setFocusable(writing);
        input.setFocusableInTouchMode(writing);
        if (writing) {
            input.requestFocus(); input.setSelection(input.getText().length());
            imm.restartInput(input);
        } else {
            input.hideKeyboard();
            View f = m == LIST ? convos : m == THREAD ? thread : m == MENU ? list : m == RECORD ? recordView : m == IMAGE ? image : notice;
            f.setFocusable(true);
            f.requestFocus();
            imm.restartInput(f);
        }
    }

    final Runnable hideToast = () -> toast.setVisibility(View.GONE);

    void flash(String s) {
        toast.setText(s);
        toast.setVisibility(View.VISIBLE);
        h.removeCallbacks(hideToast);
        h.postDelayed(hideToast, 3000);
    }

    void onError(Exception e) {
        if (e instanceof Gateway.ApiError && ((Gateway.ApiError) e).code == 401) flash(getString(R.string.no_access));
        else if (e instanceof Gateway.ApiError && ((Gateway.ApiError) e).code == 403) flash(getString(R.string.blocked_by_access));
        else flash(getString(R.string.no_connection));
    }

    // ---------------------------------------------------------------- List

    static String service(String s) {
        switch (s) {
            case "signal": return "Signal";
            case "telegram": return "Telegram";
            case "whatsapp": return "WhatsApp";
            case "": return "Matrix";
            default: return s;
        }
    }

    static String when(long ts) {
        Calendar c = Calendar.getInstance(), today = Calendar.getInstance();
        c.setTimeInMillis(ts);
        boolean same = c.get(Calendar.YEAR) == today.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(same ? "HH:mm" : "d MMM HH:mm", Locale.getDefault()).format(new Date(ts));
    }

    void loadList() {
        final Gateway g = gateway;
        if (g == null) return;
        bg.execute(() -> {
            try {
                JSONObject o = g.rooms();
                runOnUiThread(() -> {
                    rooms = o.optJSONArray("rooms");
                    if (rooms == null) rooms = new JSONArray();
                    version = Math.max(version, o.optLong("version"));
                    showList();
                });
            } catch (Exception e) { runOnUiThread(() -> onError(e)); }
        });
    }

    void showList() {
        Conversations.Row prev = convos.current();
        Object prevTag = prev == null ? null : prev.tag;
        List<Conversations.Row> l = new ArrayList<>();
        int sel = 0, unread = 0;
        for (int i = 0; i < rooms.length(); i++) { JSONObject r = rooms.optJSONObject(i); if (r != null) unread += Math.max(0, r.optInt("unread")); }
        Notifier.badge(this, unread);
        for (int i = 0; i < rooms.length(); i++) {
            JSONObject r = rooms.optJSONObject(i);
            if (r == null) continue;
            String id = r.optString("id");
            services.put(id, r.optString("service"));
            String sub = service(r.optString("service")) + (r.optLong("ts") > 0 ? " · " + when(r.optLong("ts")) : "") + " · " + preview(r.optString("preview"));
            boolean draft = drafts.get(id) != null && !drafts.get(id).trim().isEmpty();
            if (id.equals(prevTag)) sel = l.size();
            l.add(new Conversations.Row(r.optString("name"), sub, r.optInt("unread"), draft, id));
        }
        if (l.isEmpty()) l.add(new Conversations.Row(getString(R.string.no_chats), null, 0, false, null));
        convos.set(l, sel, -1);
    }

    String preview(String p) {
        if (p.startsWith("🎤")) return getString(R.string.voice_message);
        if (p.startsWith("🖼")) return getString(R.string.photo);
        if (p.startsWith("🎞")) return getString(R.string.video);
        if (p.startsWith("🔒")) return getString(R.string.locked);
        return p;
    }

    // ---------------------------------------------------------------- Conversation

    void open(String id, String name) {
        room = id; roomName = name; before = null;
        header.setText(name);
        messages.clear();
        thread.set(name, new ArrayList<>(), -1);
        show(THREAD);
        loadThread(true);
    }

    void close() {
        room = null;
        stopPlaying();
        show(LIST);
        loadList();
    }

    /** Fetch the newest messages (replaces the thread; older stay reachable via 'before'). */
    void loadThread(final boolean firstTime) {
        final String r = room;
        final Gateway g = gateway;
        if (r == null || g == null) return;
        bg.execute(() -> {
            try {
                JSONObject o = g.messages(r, null);
                final List<Bubbles.Bubble> l = bubbles(o.optJSONArray("messages"));
                final String more = o.optString("before", "");
                // mark read (last message)
                if (!l.isEmpty()) try { g.markRead(r, l.get(l.size() - 1).eid); } catch (Exception ignored) { }
                runOnUiThread(() -> {
                    if (!r.equals(room)) return;
                    String prevSel = thread.selected() == null ? null : thread.selected().eid;
                    boolean atEnd = thread.focus < 0 || thread.focus >= messages.size() - 1;
                    messages.clear();
                    messages.addAll(l);
                    before = more;
                    int start = -1;
                    if (!firstTime && !atEnd && prevSel != null)
                        for (int i = 0; i < l.size(); i++) if (l.get(i).eid.equals(prevSel)) start = i;
                    thread.set(roomName, new ArrayList<>(messages), start);
                });
            } catch (Exception e) { runOnUiThread(() -> onError(e)); }
        });
    }

    /** Prepend older messages (from the top of the thread). */
    void loadOlder() {
        final String r = room, v = before;
        final Gateway g = gateway;
        if (r == null || g == null || v == null || v.isEmpty() || loadingOlder) { if (v != null && v.isEmpty()) flash(getString(R.string.start_of_chat)); return; }
        loadingOlder = true;
        flash(getString(R.string.loading));
        bg.execute(() -> {
            try {
                JSONObject o = g.messages(r, v);
                final List<Bubbles.Bubble> l = bubbles(o.optJSONArray("messages"));
                final String more = o.optString("before", "");
                runOnUiThread(() -> {
                    loadingOlder = false;
                    if (!r.equals(room)) return;
                    messages.addAll(0, l);
                    before = more;
                    thread.set(roomName, new ArrayList<>(messages), Math.max(0, l.size() - 1));
                    if (l.isEmpty()) flash(getString(R.string.start_of_chat));
                });
            } catch (Exception e) { runOnUiThread(() -> { loadingOlder = false; onError(e); }); }
        });
    }

    List<Bubbles.Bubble> bubbles(JSONArray a) {
        List<Bubbles.Bubble> l = new ArrayList<>();
        if (a == null) return l;
        Set<String> others = new HashSet<>();
        for (int i = 0; i < a.length(); i++) { JSONObject m = a.optJSONObject(i); if (m != null && !m.optBoolean("own")) others.add(m.optString("from")); }
        boolean group = others.size() > 1; // show the sender only when several people write
        for (int i = 0; i < a.length(); i++) {
            JSONObject m = a.optJSONObject(i);
            if (m == null) continue;
            String kind = m.optString("kind", "text"), body = m.optString("body");
            String t;
            switch (kind) {
                case "voice": t = "🎤 " + getString(R.string.voice_message) + duration(m.optInt("length_ms")); break;
                case "audio": t = "🎵 " + body + duration(m.optInt("length_ms")); break;
                case "image": t = "🖼 " + getString(R.string.photo) + size(m.optInt("size")); break;
                case "video": t = "🎞 " + getString(R.string.video) + size(m.optInt("size")); break;
                case "file": t = "📎 " + body + size(m.optInt("size")); break;
                case "locked": t = "🔒 " + getString(R.string.locked); break;
                case "emote": t = "* " + m.optString("from") + " " + body; break;
                default: t = body;
            }
            boolean mine = m.optBoolean("own");
            String head = (group && !mine ? m.optString("from") + " · " : "") + when(m.optLong("ts"));
            Bubbles.Bubble b = new Bubbles.Bubble(i, t, head, mine, 0);
            b.eid = m.optString("id"); b.kind = kind; b.hasMedia = !m.optString("media").isEmpty();
            l.add(b);
        }
        return l;
    }

    static String duration(int ms) { if (ms <= 0) return ""; int s = (ms + 500) / 1000; return String.format(Locale.ROOT, " %d:%02d", s / 60, s % 60); }

    static String size(int b) { return b <= 0 ? "" : b < 1024 * 1024 ? " (" + (b + 1023) / 1024 + " kB)" : String.format(Locale.ROOT, " (%.1f MB)", b / 1048576f); }

    /** Dot on a message: what you can do with it. */
    void messageMenu() {
        final Bubbles.Bubble b = thread.selected();
        List<Ui.Item> it = new ArrayList<>();
        actions = new ArrayList<>();
        if (b != null && b.hasMedia && ("voice".equals(b.kind) || "audio".equals(b.kind))) {
            it.add(new Ui.Item(getString(R.string.play))); actions.add(() -> playVoice(b));
        }
        if (b != null && b.hasMedia && "image".equals(b.kind)) {
            it.add(new Ui.Item(getString(R.string.view_photo))); actions.add(() -> showImage(b));
        }
        it.add(new Ui.Item(getString(R.string.reply))); actions.add(this::compose);
        it.add(new Ui.Item(getString(R.string.dictate))); actions.add(this::startDictation);
        it.add(new Ui.Item(getString(R.string.record_voice))); actions.add(this::startRecording);
        it.add(new Ui.Item(getString(R.string.refresh))); actions.add(() -> { show(THREAD); loadThread(false); });
        list.set(it, 0);
        list.hint = "";
        show(MENU);
    }

    // ---------------------------------------------------------------- Writing

    void compose() {
        input.setSingleLine(false);
        input.setMaxLines(4);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        String e = drafts.get(room);
        input.setText(e == null ? "" : e);
        show(WRITE);
    }

    int line(boolean last) {
        Layout l = input.getLayout();
        if (l == null) return 0;
        return last ? l.getLineCount() - 1 : l.getLineForOffset(input.getSelectionStart());
    }

    void send() {
        final String t = input.getText().toString().trim();
        if (t.isEmpty()) { flash(getString(R.string.please_enter_message)); return; }
        final String r = room, txn = UUID.randomUUID().toString();
        final Gateway g = gateway;
        drafts.remove(r);
        input.setText("");
        show(THREAD);
        flash(getString(R.string.sending));
        bg.execute(() -> {
            try {
                g.send(r, t, txn);
                runOnUiThread(() -> loadThread(false));
            } catch (Exception e) {
                runOnUiThread(() -> { drafts.put(r, t); flash(getString(R.string.not_sent)); });
            }
        });
    }

    // ---------------------------------------------------------------- Voice message

    final java.util.HashMap<String, String> services = new java.util.HashMap<>();
    String recMime = "audio/mp4";
    boolean dictating; // true: the recording is transcribed (text), not sent as a voice message

    void startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            show(THREAD);
            return;
        }
        stopPlaying();
        dictating = false;
        // Signal accepts voice messages only as AAC (ADTS), Telegram and others as MP4/M4A
        boolean adts = "signal".equals(services.get(room));
        recMime = adts ? "audio/aac" : "audio/mp4";
        recFile = new File(getCacheDir(), adts ? "voice.aac" : "voice.m4a");
        try {
            rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(adts ? MediaRecorder.OutputFormat.AAC_ADTS : MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioSamplingRate(16000);
            rec.setAudioChannels(1);
            rec.setAudioEncodingBitRate(32000);
            rec.setMaxDuration((int) MAX_RECORD);
            rec.setOnInfoListener((r, what, extra) -> { if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) sendRecording(); });
            rec.setOutputFile(recFile.getPath());
            rec.prepare();
            rec.start();
        } catch (Exception e) {
            if (rec != null) rec.release();
            rec = null;
            show(THREAD);
            flash(getString(R.string.mic_unavailable));
            return;
        }
        recStart = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        show(RECORD);
        h.post(tick);
    }

    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (mode != RECORD) return;
            recordView.invalidate();
            h.postDelayed(this, 250);
        }
    };

    boolean stopRecording() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (rec == null) return false;
        boolean ok = true;
        try { rec.stop(); } catch (Exception e) { ok = false; } // too short
        rec.release();
        rec = null;
        return ok;
    }

    void discardRecording() {
        stopRecording();
        dictating = false;
        if (recFile != null && !recFile.delete()) recFile.deleteOnExit();
        show(THREAD);
    }

    // ---------------------------------------------------------------- Dictation (speech to text)

    /** Like recording, but the result is transcribed; always M4A (does not go into the room as audio). */
    void startDictation() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            show(THREAD);
            return;
        }
        stopPlaying();
        dictating = true;
        recMime = "audio/mp4";
        recFile = new File(getCacheDir(), "dictate.m4a");
        try {
            rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioSamplingRate(16000);
            rec.setAudioChannels(1);
            rec.setAudioEncodingBitRate(32000);
            rec.setMaxDuration((int) MAX_RECORD);
            rec.setOnInfoListener((r, what, extra) -> { if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) finishDictation(); });
            rec.setOutputFile(recFile.getPath());
            rec.prepare();
            rec.start();
        } catch (Exception e) {
            if (rec != null) rec.release();
            rec = null;
            dictating = false;
            show(THREAD);
            flash(getString(R.string.mic_unavailable));
            return;
        }
        recStart = SystemClock.elapsedRealtime();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        show(RECORD);
        h.post(tick);
    }

    /** Stop recording, send to the gateway, put the recognised text into the write field for review. */
    void finishDictation() {
        final long ms = SystemClock.elapsedRealtime() - recStart;
        boolean ok = stopRecording();
        dictating = false;
        show(THREAD);
        if (!ok || ms < 700) {
            if (recFile != null && !recFile.delete()) recFile.deleteOnExit();
            flash(getString(R.string.too_short));
            return;
        }
        final File f = recFile;
        final String r = room, mime = recMime;
        final Gateway g = gateway;
        flash(getString(R.string.transcribing));
        bg.execute(() -> {
            String text = null;
            try { text = g.transcribe(f, mime); } catch (Exception e) { }
            if (!f.delete()) f.deleteOnExit();
            final String t = text;
            runOnUiThread(() -> {
                if (t == null) { flash(getString(R.string.transcribe_failed)); return; }
                if (t.trim().isEmpty()) { flash(getString(R.string.transcribe_empty)); return; }
                if (r == null || !r.equals(room)) return; // room switched in the meantime
                String prev = drafts.get(r);
                drafts.put(r, (prev == null || prev.trim().isEmpty()) ? t : prev + " " + t);
                compose();
            });
        });
    }

    void sendRecording() {
        final long ms = SystemClock.elapsedRealtime() - recStart;
        boolean ok = stopRecording();
        show(THREAD);
        if (!ok || ms < 700) { flash(getString(R.string.too_short)); return; }
        final File f = recFile;
        final String r = room, mime = recMime;
        final Gateway g = gateway;
        flash(getString(R.string.sending));
        bg.execute(() -> {
            try {
                g.voice(r, f, ms, mime);
                if (!f.delete()) f.deleteOnExit();
                runOnUiThread(() -> loadThread(false));
            } catch (Exception e) { runOnUiThread(() -> flash(getString(R.string.not_sent))); }
        });
    }

    void playVoice(final Bubbles.Bubble b) {
        show(THREAD);
        stopPlaying();
        final String r = room;
        final Gateway g = gateway;
        final File f = new File(getCacheDir(), "play.m4a");
        flash(getString(R.string.loading));
        bg.execute(() -> {
            try {
                g.media(r, b.eid, f);
                runOnUiThread(() -> {
                    try {
                        play = new MediaPlayer();
                        play.setDataSource(f.getPath());
                        play.setOnCompletionListener(m -> stopPlaying());
                        play.prepare();
                        play.start();
                        playingEvent = b.eid;
                        flash(getString(R.string.playing));
                    } catch (Exception e) { stopPlaying(); flash(getString(R.string.not_playable)); }
                });
            } catch (Exception e) { runOnUiThread(() -> onError(e)); }
        });
    }

    void stopPlaying() {
        if (play != null) { try { play.release(); } catch (Exception ignored) { } play = null; }
        playingEvent = null;
        File f = new File(getCacheDir(), "play.m4a");
        if (f.exists() && !f.delete()) f.deleteOnExit(); // do not leave readable attachments lying around
    }

    // ---------------------------------------------------------------- Photo

    void showImage(final Bubbles.Bubble b) {
        show(THREAD);
        final String r = room;
        final Gateway g = gateway;
        final File f = new File(getCacheDir(), "image");
        flash(getString(R.string.loading));
        bg.execute(() -> {
            try {
                g.media(r, b.eid, f);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), o);
                int s = 1;
                while (o.outWidth / (s * 2) >= 320 && o.outHeight / (s * 2) >= 240) s *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = s;
                final Bitmap bm = BitmapFactory.decodeFile(f.getPath(), o);
                if (!f.delete()) f.deleteOnExit();
                runOnUiThread(() -> {
                    if (bm == null) { flash(getString(R.string.not_viewable)); return; }
                    image.setImageBitmap(bm);
                    show(IMAGE);
                });
            } catch (Exception e) { runOnUiThread(() -> onError(e)); }
        });
    }

    // ---------------------------------------------------------------- Keys

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (mode == WRITE && e.getAction() == KeyEvent.ACTION_DOWN) {
            int c = e.getKeyCode();
            if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { send(); return true; }
            if (c == KeyEvent.KEYCODE_BACK && input.getText().length() == 0) { drafts.remove(room); show(THREAD); return true; }
            if (c == KeyEvent.KEYCODE_DPAD_UP && line(false) == 0) { drafts.put(room, input.getText().toString()); show(THREAD); return true; }
        }
        return super.dispatchKeyEvent(e);
    }

    int composeOnRelease = -1;

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        // hold 1 = dictate (push-to-talk); audio recording is only in the menu
        if (c == KeyEvent.KEYCODE_1 && mode == THREAD) { startDictation(); return true; }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        // releasing 1 ends dictation (push-to-talk). A short tap (without long-press) does nothing.
        if (c == KeyEvent.KEYCODE_1) {
            if (mode == RECORD && dictating) finishDictation();
            return true;
        }
        if (c == composeOnRelease) {
            composeOnRelease = -1;
            if (mode == THREAD) compose();
            return true;
        }
        return super.onKeyUp(c, e);
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        switch (mode) {
            case LIST:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: convos.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: convos.move(1); return true;
                    case KeyEvent.KEYCODE_STAR: loadList(); flash(getString(R.string.refreshing)); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                        Conversations.Row z = convos.current();
                        if (z != null && z.tag != null) open((String) z.tag, z.text);
                        return true;
                    }
                }
                break;
            case THREAD:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: if (!thread.scroll(-1)) loadOlder(); return true;
                    // open the reply field only on release: otherwise the keyboard gets the release (# opens a menu there)
                    case KeyEvent.KEYCODE_DPAD_DOWN: if (!thread.scroll(1)) { e.startTracking(); composeOnRelease = c; } return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: messageMenu(); return true;
                    case KeyEvent.KEYCODE_POUND: e.startTracking(); composeOnRelease = c; return true;
                    case KeyEvent.KEYCODE_1: e.startTracking(); return true; // hold: dictate (microphone on the 1)
                    case KeyEvent.KEYCODE_BACK: if (play != null) { stopPlaying(); flash(getString(R.string.stopped)); } else close(); return true;
                }
                break;
            case MENU:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: list.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: list.move(1); return true;
                    case KeyEvent.KEYCODE_BACK: show(THREAD); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                        int i = list.selected();
                        if (i >= 0 && i < actions.size()) actions.get(i).run();
                        return true;
                    }
                }
                break;
            case RECORD:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: if (dictating) finishDictation(); else sendRecording(); return true;
                    case KeyEvent.KEYCODE_BACK: discardRecording(); flash(getString(R.string.discarded)); return true;
                }
                return true;
            case IMAGE:
                if (c == KeyEvent.KEYCODE_BACK || c == KeyEvent.KEYCODE_DPAD_CENTER) { image.setImageBitmap(null); show(THREAD); return true; }
                return true;
        }
        return super.onKeyDown(c, e);
    }

    /** Recording screen: red dot, elapsed time, key hint. */
    final class RecordView extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float k = Ui.scale(MainActivity.this);

        RecordView() { super(MainActivity.this); setFocusable(true); setDefaultFocusHighlightEnabled(false); p.setTypeface(Ui.FONT); }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Ui.BG);
            float w = getWidth(), hh = getHeight();
            long ms = SystemClock.elapsedRealtime() - recStart;
            p.setColor(0xffff3b30);
            if ((ms / 500) % 2 == 0) c.drawCircle(w / 2, hh * 0.3f, 14 * k, p);
            p.setColor(Ui.FG);
            p.setTextSize(48 * k);
            String t = duration((int) ms).trim();
            if (t.isEmpty()) t = "0:00";
            c.drawText(t, (w - p.measureText(t)) / 2, hh * 0.3f + 70 * k, p);
            p.setTextSize(18 * k);
            p.setColor(Ui.DIM);
            String a = roomName;
            c.drawText(Ui.fit(p, a, w - 20), (w - Math.min(w - 20, p.measureText(a))) / 2, hh * 0.3f + 105 * k, p);
            String hint = getString(dictating ? R.string.dictate_hint : R.string.record_hint);
            p.setTextSize(15 * k);
            c.drawText(Ui.fit(p, hint, w - 10), Math.max(5, (w - p.measureText(hint)) / 2), hh - 10 * k, p);
        }
    }
}
