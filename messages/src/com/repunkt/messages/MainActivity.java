package com.repunkt.messages;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Messages: SMS in the MP02 menu style, built to be the phone's default SMS app.
 *
 * List: conversations, newest first, unread count on the right. Punkt opens, * new message,
 *   # options (call, delete), Call key calls the contact.
 * Conversation: up/down from message to message, Punkt (or down past the newest) writes,
 *   # options for the selected message, Call key calls, Back to the list.
 * Writing: Punkt sends, up on the first line (or Back on an empty field) returns to reading.
 *   The status line counts characters left and the number of SMS parts.
 * New message: type a name (keypad letters, T9) or a number; hold 0 for +. Punkt picks.
 */
public class MainActivity extends Activity {
    static final int LIST = 0, THREAD = 1, WRITE = 2, PICK = 3, MENU = 4;

    /** Conversation currently on screen (-1 none); read by Notifier to avoid notifying for it. */
    static volatile long onScreen = -1;

    final ExecutorService bg = Executors.newSingleThreadExecutor();
    final Handler h = new Handler();
    Ui.Rows list, menu, picks;
    Talk talk;
    Input input;
    TextView header, counter, typed;
    LinearLayout column, pick;
    int mode = LIST, menuBack = LIST;
    final List<Runnable> actions = new ArrayList<>();
    boolean visible;
    float k;

    List<Store.Conv> convs = new ArrayList<>();
    long listKeep = -2;              // thread to keep selected in the list (-2 = first conversation)
    long thread = -1;                // open conversation
    String address, name;
    final Map<Long, String> drafts = new HashMap<>();
    String pendingBody;              // shared text waiting for a recipient
    final StringBuilder digits = new StringBuilder();
    List<Contacts.Entry> contacts;   // null until loaded

    final ContentObserver observer = new ContentObserver(h) {
        @Override public void onChange(boolean self) { h.removeCallbacks(reload); h.postDelayed(reload, 300); }
    };
    final Runnable reload = () -> { loadList(); if (mode == THREAD || mode == WRITE) loadThread(); };

    // ---------------------------------------------------------------- setup

    TextView text(int px, int color) {
        TextView t = new TextView(this);
        t.setTypeface(Ui.FONT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px * k);
        t.setTextColor(color);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        k = Ui.scale(this);
        list = new Ui.Rows(this);
        list.hint = getString(R.string.hint_list);
        menu = new Ui.Rows(this);
        picks = new Ui.Rows(this);
        picks.hint = getString(R.string.hint_pick);
        talk = new Talk(this);
        talk.empty = getString(R.string.no_messages_yet);

        // Conversation: name bar, bubbles, then the write field with its status line.
        header = text(18, Ui.FG);
        header.setPadding((int) (10 * k), (int) (4 * k), (int) (8 * k), (int) (4 * k));
        View rule = new View(this);
        rule.setBackgroundColor(Ui.FAINT);
        input = new Input(this, getString(R.string.write));
        input.setHintTextColor(Ui.FAINT);
        input.setSingleLine(false);
        input.setMaxLines(3);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int c, int d) { }
            public void onTextChanged(CharSequence s, int a, int c, int d) { }
            public void afterTextChanged(Editable e) { count(); }
        });
        counter = text(14, Ui.DIM);
        counter.setPadding((int) (10 * k), 0, (int) (8 * k), (int) (3 * k));
        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, (int) k)));
        column.addView(talk, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ip.setMargins((int) (4 * k), 0, (int) (4 * k), 0);
        column.addView(input, ip);
        column.addView(counter, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // New message: what was typed, then matching contacts.
        typed = text(30, Ui.FG);
        typed.setPadding((int) (5 * k), (int) (4 * k), (int) (5 * k), (int) (2 * k));
        pick = new LinearLayout(this);
        pick.setOrientation(LinearLayout.VERTICAL);
        pick.addView(typed, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pick.addView(picks, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        FrameLayout root = new FrameLayout(this);
        root.addView(list);
        root.addView(column);
        root.addView(pick);
        root.addView(menu);
        setContentView(root);

        String[] perms = {Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS,
            Manifest.permission.RECEIVE_MMS, Manifest.permission.RECEIVE_WAP_PUSH, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE};
        for (String pm : perms) if (checkSelfPermission(pm) != PackageManager.PERMISSION_GRANTED) { requestPermissions(perms, 1); break; }
        show(LIST);
        handle(getIntent());
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) {
        Store.forgetNames();
        contacts = null;
        if (checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) list.status(getString(R.string.no_permission));
        loadList();
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); setIntent(i); handle(i); }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        header.setBackgroundColor(Ui.BG);
        typed.setBackgroundColor(Ui.BG);
        visible = true;
        try { getContentResolver().registerContentObserver(Uri.parse("content://sms"), true, observer); } catch (Exception ignored) { }
        if (mode == THREAD || mode == WRITE) onScreen = thread;
        loadList();
        if (mode == THREAD || mode == WRITE) loadThread();
    }

    @Override protected void onPause() {
        super.onPause();
        visible = false;
        onScreen = -1;
        if (mode == WRITE) drafts.put(thread, input.getText().toString());
        getContentResolver().unregisterContentObserver(observer);
        h.removeCallbacks(reload);
    }

    @Override protected void onDestroy() { bg.shutdown(); super.onDestroy(); }

    void run(Runnable r) { try { bg.execute(r); } catch (Exception ignored) { } }

    /** Entry from a notification (thread), a link or share (sms:/smsto:, text), or the launcher. */
    void handle(Intent i) {
        if (i == null) return;
        String act = i.getAction();
        if (i.hasExtra("thread")) {
            open(i.getLongExtra("thread", -1), i.getStringExtra("address"), null);
            i.removeExtra("thread");
        } else if (Intent.ACTION_SENDTO.equals(act) || (Intent.ACTION_SEND.equals(act) && i.getData() != null)) {
            String to = recipient(i.getData());
            String body = i.getStringExtra("sms_body");
            if (body == null) body = i.getStringExtra(Intent.EXTRA_TEXT);
            if (body == null) body = bodyParam(i.getData());
            if (to != null && !to.isEmpty()) openNumber(to, body);
            else { pendingBody = body; startPick(); }
        } else if (Intent.ACTION_SEND.equals(act)) {
            CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
            pendingBody = t == null ? null : t.toString();
            startPick();
        }
        setIntent(new Intent(this, MainActivity.class)); // handled; not again after a restart
    }

    /** First recipient of an sms:/smsto:/mms:/mmsto: link, or null. */
    static String recipient(Uri u) {
        if (u == null) return null;
        String s = u.getSchemeSpecificPart();
        if (s == null) return null;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        String[] all = s.split("[,;]");
        return all.length == 0 ? null : all[0].trim();
    }

    static String bodyParam(Uri u) {
        if (u == null) return null;
        String s = u.getSchemeSpecificPart();
        int q = s == null ? -1 : s.indexOf('?');
        if (q < 0) return null;
        for (String kv : s.substring(q + 1).split("&")) if (kv.startsWith("body=")) return Uri.decode(kv.substring(5));
        return null;
    }

    // ---------------------------------------------------------------- screens

    void show(int m) {
        mode = m;
        boolean writing = m == WRITE;
        list.setVisibility(m == LIST ? View.VISIBLE : View.GONE);
        column.setVisibility(m == THREAD || writing ? View.VISIBLE : View.GONE);
        pick.setVisibility(m == PICK ? View.VISIBLE : View.GONE);
        menu.setVisibility(m == MENU ? View.VISIBLE : View.GONE);
        onScreen = (m == THREAD || writing) && visible ? thread : -1;
        // Outside the write field the keyboard must not stay connected to it: the MP02 keyboard would
        // otherwise take * and digits before the app sees them.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        input.setFocusable(writing);
        input.setFocusableInTouchMode(writing);
        if (writing) {
            input.requestFocus();
            input.setSelection(input.getText().length());
            imm.restartInput(input);
        } else {
            input.hideKeyboard();
            View f = m == LIST ? list : m == THREAD ? talk : m == PICK ? picks : menu;
            f.setFocusable(true);
            f.requestFocus();
            imm.restartInput(f);
        }
        count();
    }

    // ---------------------------------------------------------------- list

    void loadList() {
        run(() -> {
            List<Store.Conv> l = Store.conversations(this);
            Notifier.badge(this);
            runOnUiThread(() -> { convs = l; fillList(); });
        });
    }

    void fillList() {
        Ui.Item cur = list.current();
        long keep = cur != null && cur.tag instanceof Store.Conv ? ((Store.Conv) cur.tag).thread : listKeep;
        List<Ui.Item> it = new ArrayList<>();
        if (!Sender.isDefault(this)) it.add(new Ui.Item(getString(R.string.make_default), getString(R.string.make_default_sub), "default"));
        it.add(new Ui.Item(getString(R.string.new_message), convs.isEmpty() ? getString(R.string.no_messages) : null, "new"));
        int sel = it.size() < 2 || convs.isEmpty() ? 0 : it.size(); // default: first conversation
        if (cur != null && "new".equals(cur.tag)) sel = it.size() - 1;
        for (Store.Conv v : convs) {
            String snip = v.snippet == null ? "" : v.snippet.replace('\n', ' ');
            if (v.type != Telephony.Sms.MESSAGE_TYPE_INBOX) snip = getString(R.string.you, snip);
            Ui.Item x = new Ui.Item(v.name, snip, v);
            x.right = v.unread > 0 ? String.valueOf(v.unread) : when(v.date);
            if (v.thread == keep) sel = it.size();
            it.add(x);
        }
        list.set(it, sel);
    }

    /** Short time: 14:05 today, weekday this week, else 12 Dec. */
    static String when(long t) {
        Calendar now = Calendar.getInstance(), c = Calendar.getInstance();
        c.setTimeInMillis(t);
        String f = c.get(Calendar.YEAR) == now.get(Calendar.YEAR) && c.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR) ? "HH:mm"
            : now.getTimeInMillis() - t < 6L * 86400000 ? "EEE" : c.get(Calendar.YEAR) == now.get(Calendar.YEAR) ? "d MMM" : "d MMM yy";
        return new SimpleDateFormat(f, Locale.getDefault()).format(new Date(t));
    }

    void openSelected() {
        Ui.Item x = list.current();
        if (x == null) return;
        if ("default".equals(x.tag)) askDefault();
        else if ("new".equals(x.tag)) startPick();
        else if (x.tag instanceof Store.Conv) { Store.Conv v = (Store.Conv) x.tag; open(v.thread, v.address, v.name); }
    }

    /** Android's own "make default SMS app?" dialog. */
    void askDefault() {
        try {
            startActivity(new Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                .putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, getPackageName()));
        } catch (Exception ignored) { }
    }

    void listOptions() {
        Ui.Item x = list.current();
        if (x == null || !(x.tag instanceof Store.Conv)) { list.nudgeHint(); return; }
        Store.Conv v = (Store.Conv) x.tag;
        List<Ui.Item> it = new ArrayList<>();
        actions.clear();
        it.add(new Ui.Item(getString(R.string.call, v.name))); actions.add(() -> call(v.address));
        it.add(new Ui.Item(getString(R.string.delete_thread))); actions.add(() -> confirmDeleteThread(v.thread, v.name, LIST));
        menu(it, "", LIST);
    }

    // ---------------------------------------------------------------- conversation

    void open(long t, String addr, String nm) {
        if (mode == WRITE) drafts.put(thread, input.getText().toString());
        thread = t;
        address = addr;
        name = nm != null ? nm : addr != null ? addr : "";
        header.setText(name);
        String d = drafts.get(t);
        if (pendingBody != null) { d = pendingBody; pendingBody = null; }
        input.setText(d == null ? "" : d);
        talk.set(new ArrayList<>());
        show(d != null && !d.isEmpty() ? WRITE : THREAD);
        Notifier.cancel(this, t);
        if (nm == null && addr != null) run(() -> { String n = Store.name(this, addr); runOnUiThread(() -> { if (thread == t) { name = n; header.setText(n); } }); });
        loadThread();
    }

    /** Open (or start) the conversation with a number. */
    void openNumber(String addr, String body) {
        if (body != null) pendingBody = body;
        run(() -> {
            long t = Store.thread(this, addr);
            runOnUiThread(() -> open(t, addr, null));
        });
    }

    void loadThread() {
        final long t = thread;
        if (t < 0) { talk.set(new ArrayList<>()); return; }
        run(() -> {
            List<Store.Msg> l = Store.messages(this, t);
            if (visible) { Store.markRead(this, t); Notifier.badge(this); }
            List<Talk.Bubble> out = new ArrayList<>();
            for (Store.Msg m : l) out.add(new Talk.Bubble(m, head(m)));
            runOnUiThread(() -> {
                if (thread != t) return;
                if (address == null && !l.isEmpty()) address = l.get(l.size() - 1).address;
                talk.set(out);
            });
        });
    }

    String head(Store.Msg m) {
        String s = when(m.date);
        if (!m.mine()) return s;
        switch (m.type) {
            case Telephony.Sms.MESSAGE_TYPE_FAILED: return s + " · " + getString(R.string.failed);
            case Telephony.Sms.MESSAGE_TYPE_OUTBOX: case Telephony.Sms.MESSAGE_TYPE_QUEUED: return s + " · " + getString(R.string.sending_short);
        }
        if (m.status == Telephony.Sms.STATUS_COMPLETE) return s + " · " + getString(R.string.delivered);
        return s;
    }

    void threadOptions() {
        Talk.Bubble b = talk.selected();
        List<Ui.Item> it = new ArrayList<>();
        actions.clear();
        if (b != null && b.m.type == Telephony.Sms.MESSAGE_TYPE_FAILED) {
            it.add(new Ui.Item(getString(R.string.resend))); actions.add(() -> resend(b.m));
        }
        if (address != null) { it.add(new Ui.Item(getString(R.string.call, name))); actions.add(() -> call(address)); }
        if (b != null) { it.add(new Ui.Item(getString(R.string.delete_message))); actions.add(() -> confirmDeleteMessage(b.m)); }
        it.add(new Ui.Item(getString(R.string.delete_thread))); actions.add(() -> confirmDeleteThread(thread, name, THREAD));
        menu(it, "", THREAD);
    }

    void confirmDeleteThread(long t, String who, int from) {
        List<Ui.Item> it = new ArrayList<>();
        actions.clear();
        it.add(new Ui.Item(getString(R.string.keep))); actions.add(() -> show(from));
        it.add(new Ui.Item(getString(R.string.delete_yes))); actions.add(() -> {
            run(() -> { Store.deleteThread(this, t); Notifier.cancel(this, t); Notifier.badge(this); runOnUiThread(this::loadList); });
            show(LIST);
            list.status(getString(R.string.deleted));
        });
        menu(it, getString(R.string.ask_delete_thread, who), from);
    }

    void confirmDeleteMessage(Store.Msg m) {
        List<Ui.Item> it = new ArrayList<>();
        actions.clear();
        it.add(new Ui.Item(getString(R.string.keep))); actions.add(() -> show(THREAD));
        it.add(new Ui.Item(getString(R.string.delete_yes))); actions.add(() -> {
            run(() -> { Store.deleteMessage(this, m.id); runOnUiThread(this::loadThread); });
            show(THREAD);
        });
        menu(it, getString(R.string.ask_delete_message), THREAD);
    }

    void resend(Store.Msg m) {
        final String to = m.address != null ? m.address : address, body = m.body;
        show(THREAD);
        if (to == null || body == null) return;
        run(() -> { Store.deleteMessage(this, m.id); Sender.send(this, to, body); runOnUiThread(this::loadThread); });
    }

    void call(String number) {
        if (number == null) return;
        boolean direct = checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
        try { startActivity(new Intent(direct ? Intent.ACTION_CALL : Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))); }
        catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- writing

    /** Status line under the write field: characters left in this part and the number of parts. */
    void count() {
        if (mode != WRITE) { counter.setText(getString(R.string.hint_thread)); return; }
        String t = input.getText().toString();
        if (t.isEmpty()) { counter.setText(getString(R.string.counter, 160, 0)); return; }
        int[] n = SmsMessage.calculateLength(t, false); // {parts, units used, units left, unit size}
        counter.setText(getString(R.string.counter, n[2], n[0]));
    }

    int line() {
        Layout l = input.getLayout();
        return l == null ? 0 : l.getLineForOffset(input.getSelectionStart());
    }

    void send() {
        final String t = input.getText().toString().trim();
        if (t.isEmpty()) { counter.setText(getString(R.string.enter_text)); return; }
        final String to = address;
        if (to == null || to.isEmpty()) return;
        final boolean def = Sender.isDefault(this);
        input.setText("");
        drafts.remove(thread);
        show(THREAD);
        counter.setText(getString(R.string.sending));
        run(() -> {
            boolean ok = Sender.send(this, to, t);
            runOnUiThread(() -> {
                if (!ok) counter.setText(getString(R.string.send_error, to));
                else if (!def) counter.setText(getString(R.string.not_default));
                else count();
                loadThread();
            });
        });
    }

    // ---------------------------------------------------------------- new message

    void startPick() {
        digits.setLength(0);
        show(PICK);
        refreshPick();
        if (contacts == null) run(() -> { List<Contacts.Entry> l = Contacts.load(this); runOnUiThread(() -> { contacts = l; refreshPick(); }); });
    }

    void refreshPick() {
        String q = digits.toString();
        typed.setText(q.isEmpty() ? getString(R.string.to) : q);
        typed.setTextColor(q.isEmpty() ? Ui.DIM : Ui.FG);
        List<Ui.Item> it = new ArrayList<>();
        if (!q.isEmpty()) it.add(new Ui.Item(q, getString(R.string.new_number), "number"));
        if (contacts != null) for (Contacts.Entry e : Contacts.match(contacts, q, 60)) {
            Ui.Item x = new Ui.Item(e.name, e.label + " · " + e.number, e);
            it.add(x);
        }
        if (it.isEmpty()) it.add(new Ui.Item(contacts == null ? getString(R.string.loading) : getString(R.string.no_match), null, null));
        // A typed number stays first; but when letters (T9) match a contact, select that contact.
        int sel = it.size() > 1 && it.get(1).tag instanceof Contacts.Entry && ((Contacts.Entry) it.get(1).tag).score < 2 ? 1 : 0;
        picks.set(it, sel);
    }

    void pickSelected() {
        Ui.Item x = picks.current();
        if (x == null) return;
        if ("number".equals(x.tag)) openNumber(digits.toString(), null);
        else if (x.tag instanceof Contacts.Entry) {
            Contacts.Entry e = (Contacts.Entry) x.tag;
            openNumber(e.number, null);
        }
    }

    // ---------------------------------------------------------------- menu

    void menu(List<Ui.Item> it, String question, int back) {
        menuBack = back;
        menu.set(it, 0);
        menu.hint = question;
        show(MENU);
    }

    // ---------------------------------------------------------------- keys

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (mode == WRITE && e.getAction() == KeyEvent.ACTION_DOWN) {
            int c = e.getKeyCode();
            if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { send(); return true; }
            if (c == KeyEvent.KEYCODE_BACK && input.getText().length() == 0) { drafts.remove(thread); show(THREAD); return true; }
            if (c == KeyEvent.KEYCODE_DPAD_UP && line() == 0) { drafts.put(thread, input.getText().toString()); show(THREAD); return true; }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        if (mode == PICK && c == KeyEvent.KEYCODE_0 && digits.length() > 0) { // 0 held: +
            digits.setCharAt(digits.length() - 1, '+');
            refreshPick();
            return true;
        }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        switch (mode) {
            case LIST:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: list.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: list.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: openSelected(); return true;
                    case KeyEvent.KEYCODE_STAR: startPick(); return true;
                    case KeyEvent.KEYCODE_POUND: listOptions(); return true;
                    case KeyEvent.KEYCODE_CALL: {
                        Ui.Item x = list.current();
                        if (x != null && x.tag instanceof Store.Conv) { call(((Store.Conv) x.tag).address); return true; }
                        break;
                    }
                }
                break;
            case THREAD:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: talk.scroll(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: if (!talk.scroll(1)) show(WRITE); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: show(WRITE); return true;
                    case KeyEvent.KEYCODE_POUND: threadOptions(); return true;
                    case KeyEvent.KEYCODE_CALL: call(address); return true;
                    case KeyEvent.KEYCODE_BACK: thread = -1; show(LIST); loadList(); return true;
                }
                break;
            case PICK:
                if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) {
                    if (e.getRepeatCount() > 0) return true;
                    digits.append((char) ('0' + c - KeyEvent.KEYCODE_0));
                    if (c == KeyEvent.KEYCODE_0) e.startTracking();
                    refreshPick();
                    return true;
                }
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: picks.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: picks.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: pickSelected(); return true;
                    case KeyEvent.KEYCODE_DEL:
                    case KeyEvent.KEYCODE_BACK:
                        if (digits.length() > 0) { digits.setLength(digits.length() - 1); refreshPick(); }
                        else { pendingBody = null; show(LIST); }
                        return true;
                }
                break;
            case MENU:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: menu.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: menu.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: {
                        int i = menu.selected();
                        if (i >= 0 && i < actions.size()) actions.get(i).run();
                        return true;
                    }
                    case KeyEvent.KEYCODE_BACK: show(menuBack); return true;
                }
                break;
        }
        return super.onKeyDown(c, e);
    }
}
