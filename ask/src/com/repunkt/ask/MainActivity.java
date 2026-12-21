package com.repunkt.ask;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.repunkt.ui.Ui;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Ask: spoken questions to Claude, through our own repunkt-agent server.
 *
 * Holding 1 on the home screen (Bold starts this app with EXTRA_LISTEN while 1 is still held) asks a
 * new question: speak, let go (or Dot), read the answer.
 * Opened from the app grid it shows the saved conversations (the server keeps them 30 days):
 * Dot opens one, hold 1 starts a new question, # deletes (press twice), Back closes.
 * In a conversation: up/down scroll, hold 1 asks a follow-up, # deletes it, Back returns to the list.
 */
public class MainActivity extends Activity {
    public static final String EXTRA_LISTEN = "listen";
    static final int LIST = 0, LISTEN = 1, THINK = 2, CONV = 3, MESSAGE = 4;
    static final long MAX_RECORD = 30_000, MIN_RECORD = 700, CONFIRM_MS = 3000;

    final ExecutorService bg = Executors.newSingleThreadExecutor();
    final Handler h = new Handler();
    Api api;
    int mode = MESSAGE;
    float k;

    String conv = "";                   // open conversation ("" = a new one)
    JSONArray turns = new JSONArray();  // its questions and answers: {q, a}
    long deleteAsked;                   // # pressed once, at this time

    Ui.Rows list;
    TextView status, body, hint;
    ScrollView scroll;

    MediaRecorder rec;
    File recFile;
    long recAt;
    boolean pendingListen; // asked to listen before we were ready

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        k = Ui.scale(this);

        list = new Ui.Rows(this);
        status = text(26 * k, Ui.FG);
        status.setGravity(Gravity.CENTER);
        status.setPadding(16, 16, 16, 16);
        body = text(22 * k, Ui.FG);
        body.setLineSpacing(0, 1.1f);
        body.setPadding((int) (8 * k), (int) (6 * k), (int) (8 * k), (int) (30 * k));
        scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.addView(body);
        hint = text(15 * k, Ui.DIM);
        hint.setGravity(Gravity.CENTER);
        hint.setSingleLine(true);

        FrameLayout root = new FrameLayout(this);
        FrameLayout.LayoutParams fill = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        FrameLayout.LayoutParams above = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        above.bottomMargin = (int) (24 * k);
        root.addView(list, fill);
        root.addView(scroll, above);
        root.addView(status, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(hint, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int) (24 * k), Gravity.BOTTOM));
        setContentView(root);

        // reading (and deleting) the hand-off file in Download needs both storage permissions; Android 8
        // grants them one by one
        String[] need = {Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.RECORD_AUDIO};
        for (String perm : need) {
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) { requestPermissions(need, 1); break; }
        }
        pendingListen = getIntent().getBooleanExtra(EXTRA_LISTEN, false);
    }

    TextView text(float px, int colour) {
        TextView t = new TextView(this);
        t.setTypeface(Ui.FONT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        t.setTextColor(colour);
        return t;
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i.getBooleanExtra(EXTRA_LISTEN, false)) pendingListen = true;
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) { connect(); }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        status.setBackgroundColor(Ui.BG);
        scroll.setBackgroundColor(Ui.BG);
        connect();
    }

    void connect() {
        if (api == null) api = Api.load(this);
        if (api == null) { message(getString(R.string.not_set_up, Api.FILE)); return; }
        if (pendingListen && mode != LISTEN && mode != THINK) {
            pendingListen = false;
            newConversation();
            listen();
        } else if (mode == MESSAGE || mode == LIST) {
            loadList();
        }
    }

    @Override protected void onStop() {
        super.onStop();
        stopRecorder(true); // never keep listening behind another app
        if (mode == LISTEN) back();
    }

    // --- screens

    void show(int m) {
        mode = m;
        list.setVisibility(m == LIST ? View.VISIBLE : View.GONE);
        scroll.setVisibility(m == CONV ? View.VISIBLE : View.GONE);
        status.setVisibility(m == LISTEN || m == THINK || m == MESSAGE ? View.VISIBLE : View.GONE);
        hint.setVisibility(m == CONV ? View.VISIBLE : View.GONE);
        if (m == CONV) hint.setText(getString(R.string.hint_conv));
    }

    void message(String m) {
        status.setText(m);
        show(MESSAGE);
    }

    /** Back from listening/thinking: to the open conversation, or the list. */
    void back() {
        if (!conv.isEmpty()) showConv(false); else loadList();
    }

    void newConversation() {
        conv = "";
        turns = new JSONArray();
    }

    // --- the list of conversations

    void loadList() {
        if (api == null) return;
        if (mode != LIST) message(getString(R.string.loading));
        final Api a = api;
        bg.execute(() -> {
            JSONObject r = null;
            Exception err = null;
            try { r = a.convs(); } catch (Exception e) { err = e; }
            final JSONObject res = r;
            final Exception e = err;
            runOnUiThread(() -> showList(res, e));
        });
    }

    void showList(JSONObject r, Exception e) {
        if (mode == LISTEN || mode == THINK || mode == CONV) return; // the user moved on meanwhile
        if (r == null) { message(errorText(e)); return; }
        JSONArray arr = r.optJSONArray("convs");
        if (arr == null || arr.length() == 0) { message(getString(R.string.empty)); return; }
        List<Ui.Item> items = new ArrayList<>();
        int keep = 0;
        Ui.Item cur = list.current();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            int n = c.optInt("turns");
            String sub = when(c.optString("updated")) + (n > 1 ? " · " + getResources().getQuantityString(R.plurals.questions, n, n) : "");
            if (cur != null && c.optString("id").equals(cur.tag)) keep = items.size();
            items.add(new Ui.Item(c.optString("title"), sub, c.optString("id")));
        }
        list.hint = getString(R.string.hint_list);
        list.set(items, keep);
        show(LIST);
    }

    /** "14:05" today, "gisteren 14:05", otherwise "di 15 dec". */
    String when(String iso) {
        Date d;
        try {
            d = new Date(java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli()); // RFC 3339 from the server
        } catch (Exception ex) {
            return "";
        }
        Calendar now = Calendar.getInstance(), c = Calendar.getInstance();
        c.setTime(d);
        String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(d);
        int days = now.get(Calendar.DAY_OF_YEAR) - c.get(Calendar.DAY_OF_YEAR) + 365 * (now.get(Calendar.YEAR) - c.get(Calendar.YEAR));
        if (days == 0) return time;
        if (days == 1) return getString(R.string.yesterday) + " " + time;
        return new SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(d);
    }

    void openSelected() {
        Ui.Item it = list.current();
        if (it == null) return;
        final String id = (String) it.tag;
        message(getString(R.string.loading));
        final Api a = api;
        bg.execute(() -> {
            JSONObject r = null;
            Exception err = null;
            try { r = a.conv(id); } catch (Exception e) { err = e; }
            final JSONObject res = r;
            final Exception e = err;
            runOnUiThread(() -> {
                if (res == null) { toast(errorText(e)); loadList(); return; }
                conv = id;
                turns = res.optJSONArray("turns") != null ? res.optJSONArray("turns") : new JSONArray();
                showConv(true);
            });
        });
    }

    void deleteAsked(final String id) {
        long now = SystemClock.uptimeMillis();
        if (now - deleteAsked > CONFIRM_MS) {
            deleteAsked = now;
            toast(getString(R.string.delete_confirm));
            return;
        }
        deleteAsked = 0;
        final Api a = api;
        bg.execute(() -> {
            Exception err = null;
            try { a.delete(id); } catch (Exception e) { err = e; }
            final Exception e = err;
            runOnUiThread(() -> {
                if (e != null) { toast(errorText(e)); return; }
                toast(getString(R.string.deleted));
                if (id.equals(conv)) newConversation();
                mode = MESSAGE;
                loadList();
            });
        });
    }

    // --- one conversation

    /** Shows every question (dim) and answer; scrolled to the last question, or kept where it was. */
    void showConv(boolean toLast) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int lastQ = 0;
        for (int i = 0; i < turns.length(); i++) {
            JSONObject t = turns.optJSONObject(i);
            if (t == null) continue;
            if (sb.length() > 0) sb.append("\n\n");
            lastQ = sb.length();
            int s = sb.length();
            sb.append(t.optString("q"));
            sb.setSpan(new ForegroundColorSpan(Ui.DIM), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new AbsoluteSizeSpan((int) (18 * k)), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append("\n");
            sb.append(t.optString("a"));
        }
        body.setText(sb);
        show(CONV);
        if (toLast) {
            final int off = lastQ;
            scroll.post(() -> {
                Layout l = body.getLayout();
                int y = l == null ? 0 : l.getLineTop(l.getLineForOffset(off)) + body.getPaddingTop() - (int) (4 * k);
                scroll.scrollTo(0, Math.max(0, y));
            });
        }
    }

    // --- listening

    void listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast(getString(R.string.no_mic));
            back();
            return;
        }
        stopRecorder(true);
        recFile = new File(getCacheDir(), "question.m4a");
        try {
            rec = new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioSamplingRate(16000);
            rec.setAudioChannels(1);
            rec.setAudioEncodingBitRate(32000);
            rec.setMaxDuration((int) MAX_RECORD);
            rec.setOnInfoListener((r, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) finishListening();
            });
            rec.setOutputFile(recFile.getPath());
            rec.prepare();
            rec.start();
        } catch (Exception e) {
            stopRecorder(true);
            toast(getString(R.string.no_mic));
            back();
            return;
        }
        recAt = SystemClock.uptimeMillis();
        status.setText(getString(conv.isEmpty() ? R.string.listening : R.string.listening_more));
        show(LISTEN);
    }

    /** Stops the recorder; with discard the clip is thrown away. Returns whether a clip was made. */
    boolean stopRecorder(boolean discard) {
        if (rec == null) return false;
        boolean ok = true;
        try { rec.stop(); } catch (Exception e) { ok = false; }
        rec.release();
        rec = null;
        if ((discard || !ok) && recFile != null && !recFile.delete()) recFile.deleteOnExit();
        return ok && !discard;
    }

    void finishListening() {
        if (mode != LISTEN) return;
        long took = SystemClock.uptimeMillis() - recAt;
        if (!stopRecorder(took < MIN_RECORD)) {
            toast(getString(R.string.too_short));
            back();
            return;
        }
        ask(recFile);
    }

    void ask(final File f) {
        status.setText(getString(R.string.thinking));
        show(THINK);
        final Api a = api;
        final String c = conv;
        bg.execute(() -> {
            JSONObject r = null;
            Exception err = null;
            try { r = a.ask(f, c); } catch (Exception e) { err = e; }
            if (!f.delete()) f.deleteOnExit();
            final JSONObject res = r;
            final Exception e = err;
            runOnUiThread(() -> answered(res, e));
        });
    }

    void answered(JSONObject r, Exception e) {
        if (r == null) {
            toast(errorText(e));
            back();
            return;
        }
        String id = r.optString("conv", "");
        if (!id.equals(conv)) turns = new JSONArray(); // a new conversation (or the old one had expired)
        conv = id;
        try {
            JSONObject t = new JSONObject();
            t.put("q", r.optString("question"));
            t.put("a", r.optString("answer"));
            turns.put(t);
        } catch (Exception ignored) { }
        showConv(true);
    }

    String errorText(Exception e) {
        return e instanceof Api.ApiError ? e.getMessage() : getString(R.string.offline);
    }

    void toast(String m) { android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_LONG).show(); }

    // --- keys

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        switch (mode) {
            case LISTEN:
                if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { finishListening(); return true; }
                if (c == KeyEvent.KEYCODE_BACK) { stopRecorder(true); back(); return true; }
                return true; // swallow other keys while listening; releasing 1 ends it
            case THINK:
                return c != KeyEvent.KEYCODE_BACK || super.onKeyDown(c, e);
            case LIST:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: list.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: list.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: openSelected(); return true;
                    case KeyEvent.KEYCODE_POUND: {
                        Ui.Item it = list.current();
                        if (it != null) deleteAsked((String) it.tag);
                        return true;
                    }
                }
                break;
            case CONV: {
                int page = (int) (scroll.getHeight() * 0.7f);
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: scroll.smoothScrollBy(0, -page); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: scroll.smoothScrollBy(0, page); return true;
                    case KeyEvent.KEYCODE_POUND: if (!conv.isEmpty()) deleteAsked(conv); return true;
                    case KeyEvent.KEYCODE_BACK: newConversation(); mode = MESSAGE; loadList(); return true;
                }
                break;
            }
        }
        if (c == KeyEvent.KEYCODE_1) { if (e.getRepeatCount() == 0) e.startTracking(); return true; }
        return super.onKeyDown(c, e);
    }

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_1 && mode != LISTEN && mode != THINK) {
            if (mode != CONV) newConversation(); // from the list: a new question; in a conversation: a follow-up
            listen();
            return true;
        }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        // the release of 1 may arrive here without its press: Bold saw the press and started us
        if (c == KeyEvent.KEYCODE_1 && mode == LISTEN) { finishListening(); return true; }
        if (c == KeyEvent.KEYCODE_1) return true;
        return super.onKeyUp(c, e);
    }

    @Override protected void onDestroy() {
        stopRecorder(true);
        bg.shutdownNow();
        super.onDestroy();
    }
}
