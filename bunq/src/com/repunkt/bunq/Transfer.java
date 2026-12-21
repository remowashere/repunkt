package com.repunkt.bunq;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.io.File;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Making a transfer: a small form (to, amount, description), a list to pick the payee from, the PIN,
 * and dictation (hold 1, speak, release). The phone only proposes; the server decides whether it is
 * paid directly (known payee, within the daily limit) or set up as a draft to approve in the bunq app.
 */
final class Transfer {
    static final int E_AMOUNT = 1, E_DESC = 2, E_IBAN = 3, E_NAME = 4, E_PIN = 5, E_LABEL = 6;
    static final long MAX_RECORD = 30_000;

    final MainActivity a;
    final Ui.Rows form, pick;
    final LinearLayout box;
    final TextView label;
    final Input field;

    long from;
    String fromName = "";
    String toName = "", toIban = "", amount = "", desc = "";
    boolean known, own;
    String idem = newIdem();
    JSONArray payees;          // from the server, loaded once per form
    int editing;
    boolean busy, done;
    android.media.MediaRecorder rec;
    File recFile;
    long recStart;

    Transfer(MainActivity a) {
        this.a = a;
        form = new Ui.Rows(a);
        pick = new Ui.Rows(a);
        form.rightBelow = true;
        float k = Ui.scale(a);
        label = new TextView(a);
        label.setTypeface(Ui.FONT);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * k);
        label.setTextColor(Ui.DIM);
        field = new Input(a, "");
        // The keypad IME sends the dot as an editor action ("done") in some fields (the PIN, a
        // password field) instead of a key: treat both the same, once.
        field.setOnEditorActionListener((v, action, ev) -> { confirmEdit(); return true; });
        // in the amount, show the * (or #) typed for the comma as a comma
        field.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence t, int st, int c, int af) { }
            public void onTextChanged(CharSequence t, int st, int b, int c) { }
            public void afterTextChanged(android.text.Editable e) {
                if (editing != E_AMOUNT) return;
                for (int i = 0; i < e.length(); i++) {
                    char ch = e.charAt(i);
                    if (ch == '*' || ch == '#') e.replace(i, i + 1, ",");
                }
            }
        });
        field.setHintTextColor(Ui.FAINT);
        box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.ROW_X - 4, (int) (Ui.HEAD * k * 0.6f), 8, 12);
        box.addView(label);
        box.addView(field);
    }

    static String newIdem() { return UUID.randomUUID().toString(); }

    String s(int id) { return a.getString(id); }

    // --- starting

    /** Open an empty form for this account. */
    void start(long account, String name) {
        from = account;
        fromName = name;
        toName = ""; toIban = ""; amount = ""; desc = "";
        known = false; own = false; done = false;
        idem = newIdem();
        payees = null;
        loadPayees(false);
        showForm(0);
    }

    void changed() { idem = newIdem(); } // a different transfer: never confused with an earlier attempt

    void loadPayees(final boolean thenPick) {
        final Api api = a.api;
        final long acc = from;
        a.bg.execute(() -> {
            try {
                JSONArray arr = api.payees(acc).optJSONArray("payees");
                a.runOnUiThread(() -> { payees = arr == null ? new JSONArray() : arr; if (thenPick) openPick(null); });
            } catch (Exception e) {
                a.runOnUiThread(() -> { if (thenPick) { a.show(MainActivity.FORM); form.status(a.errorText(e)); } });
            }
        });
    }

    // --- the form

    void showForm(int select) {
        List<Ui.Item> it = new ArrayList<>();
        Ui.Item to = new Ui.Item(toName.isEmpty() ? s(R.string.choose_payee) : toName,
            s(R.string.to) + (toIban.isEmpty() ? "" : " · " + mask(toIban)), "to");
        it.add(to);
        it.add(new Ui.Item(amount.isEmpty() ? s(R.string.enter_amount) : "€ " + MainActivity.money(amount, "EUR", false),
            s(R.string.amount), "amount"));
        it.add(new Ui.Item(desc.isEmpty() ? s(R.string.no_description) : desc, s(R.string.description), "desc"));
        String go = own ? s(R.string.go_own) : known ? s(R.string.go_pay) : s(R.string.go_draft);
        String why = own ? s(R.string.why_own) : known ? s(R.string.why_pay) : s(R.string.why_draft);
        it.add(new Ui.Item(go, why, "go"));
        form.hint = s(R.string.from) + " " + fromName + " · " + s(R.string.hold1);
        form.set(it, select);
        a.show(MainActivity.FORM);
    }

    void activate() {
        Ui.Item cur = form.current();
        if (cur == null) return;
        switch ((String) cur.tag) {
            case "to": if (payees == null) { form.status(s(R.string.loading)); loadPayees(true); } else openPick(null); break;
            case "amount": edit(E_AMOUNT); break;
            case "desc": edit(E_DESC); break;
            case "go": confirm(); break;
        }
    }

    void confirm() {
        if (toIban.isEmpty()) { form.set(form.items(), 0); form.status(s(R.string.choose_payee)); return; }
        if (amount.isEmpty()) { form.set(form.items(), 1); form.status(s(R.string.enter_amount)); return; }
        edit(E_PIN);
    }

    // --- picking a payee

    /** The payee list; with candidates (from dictation) only those. */
    void openPick(JSONArray only) {
        JSONArray src = only != null ? only : payees;
        List<Ui.Item> it = new ArrayList<>();
        if (only == null) it.add(new Ui.Item(s(R.string.type_iban), s(R.string.type_iban_sub), "typed"));
        for (int i = 0; src != null && i < src.length(); i++) {
            JSONObject p = src.optJSONObject(i);
            if (p == null) continue;
            String sub = p.optBoolean("own") ? s(R.string.own_account) + " · " + p.optString("holder") : mask(p.optString("iban"));
            if (!p.optString("bank_as").isEmpty()) sub = sub + " · " + p.optString("bank_as");
            it.add(new Ui.Item(p.optString("name"), sub, p));
        }
        pick.hint = s(R.string.pick_hint);
        pick.set(it, 0);
        a.show(MainActivity.PICK);
    }

    static final String[] KEYS = {"", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"};

    /** Keypad letter jump: 2 = next name starting with a, b or c (again: the one after), and so on. */
    void jump(int digit) {
        List<Ui.Item> items = pick.items();
        String letters = KEYS[digit];
        int n = items.size();
        for (int step = 1; step <= n; step++) {
            int i = (pick.selected() + step) % n;
            Ui.Item it = items.get(i);
            if (!(it.tag instanceof JSONObject) || it.text == null || it.text.isEmpty()) continue;
            char c = java.text.Normalizer.normalize(it.text.substring(0, 1), java.text.Normalizer.Form.NFD).toLowerCase().charAt(0);
            if (letters.indexOf(c) >= 0) {
                pick.move(i - pick.selected());
                return;
            }
        }
        pick.status(s(R.string.no_name_with) + " " + letters.toUpperCase());
    }

    JSONObject labelling; // the payee being named

    /** 0 in the list: give the selected payee your own name ("Anouk bunq" instead of "A. de Vries"). */
    void label() {
        Ui.Item cur = pick.current();
        if (cur == null || !(cur.tag instanceof JSONObject) || ((JSONObject) cur.tag).optBoolean("own")) {
            pick.status(s(R.string.label_which));
            return;
        }
        labelling = (JSONObject) cur.tag;
        edit(E_LABEL);
    }

    void saveLabel(final String name) {
        final JSONObject p = labelling;
        final Api api = a.api;
        a.show(MainActivity.PICK);
        pick.status(s(R.string.saving));
        a.bg.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("iban", p.optString("iban"));
                body.put("name", name);
                api.json("/v1/payees/label", body);
                a.runOnUiThread(() -> { payees = null; loadPayees(true); });
            } catch (final Exception e) {
                a.runOnUiThread(() -> pick.status(a.errorText(e)));
            }
        });
    }

    void picked() {
        Ui.Item cur = pick.current();
        if (cur == null) return;
        if ("typed".equals(cur.tag)) { edit(E_IBAN); return; }
        JSONObject p = (JSONObject) cur.tag;
        toName = p.optString("name");
        toIban = p.optString("iban");
        known = true;
        own = p.optBoolean("own");
        changed();
        showForm(1);
    }

    // --- editing a field (or the PIN)

    void edit(int what) {
        editing = what;
        field.setText("");
        switch (what) {
            case E_AMOUNT:
                label.setText(s(R.string.amount));
                field.setInputType(InputType.TYPE_CLASS_PHONE); // digits plus * and #; * is the comma
                field.setHint(s(R.string.amount_hint));
                if (!amount.isEmpty()) field.setText(amount.replace('.', ','));
                break;
            case E_DESC:
                label.setText(s(R.string.description));
                field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
                field.setHint(s(R.string.optional));
                field.setText(desc);
                break;
            case E_IBAN:
                label.setText(s(R.string.iban));
                field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                field.setHint("NL00BANK0123456789");
                break;
            case E_NAME:
                label.setText(s(R.string.payee_name));
                field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
                field.setHint("");
                break;
            case E_LABEL:
                label.setText(s(R.string.label_for) + " " + mask(labelling.optString("iban")));
                field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
                field.setHint(labelling.optString("bank_as", labelling.optString("name")));
                field.setText(labelling.optString("bank_as").isEmpty() ? "" : labelling.optString("name"));
                break;
            case E_PIN:
                label.setText(s(R.string.pin_for) + " " + (own || known ? s(R.string.go_pay_short) : s(R.string.go_draft_short))
                    + " € " + MainActivity.money(amount, "EUR", false));
                field.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
                field.setHint("••••");
                break;
        }
        field.setSelection(field.getText().length());
        a.show(MainActivity.EDIT);
    }

    long lastConfirm;

    /** The dot in the edit field, by key or by editor action; a double delivery counts once. */
    void confirmEdit() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastConfirm < 400) return;
        lastConfirm = now;
        saveEdit();
    }

    void saveEdit() {
        String v = field.getText().toString().trim();
        switch (editing) {
            case E_AMOUNT: {
                String n = normalise(v);
                if (n == null) { a.flash(s(R.string.bad_amount)); return; }
                amount = n; changed(); showForm(2); return;
            }
            case E_DESC:
                if (v.length() > 140) v = v.substring(0, 140);
                desc = v; changed(); showForm(3); return;
            case E_IBAN: {
                String iban = v.replace(" ", "").toUpperCase();
                if (!ibanOk(iban)) { a.flash(s(R.string.bad_iban)); return; }
                toIban = iban; toName = ""; own = false; known = false;
                if (payees != null) for (int i = 0; i < payees.length(); i++) {
                    JSONObject p = payees.optJSONObject(i);
                    if (p != null && iban.equals(p.optString("iban"))) { toName = p.optString("name"); known = true; own = p.optBoolean("own"); }
                }
                changed();
                if (toName.isEmpty()) edit(E_NAME); else showForm(1);
                return;
            }
            case E_NAME:
                if (v.isEmpty()) { a.flash(s(R.string.payee_name)); return; }
                toName = v; changed(); showForm(1); return;
            case E_LABEL:
                saveLabel(v); return; // empty = back to the bank's name
            case E_PIN:
                if (v.length() < 4) { a.flash(s(R.string.pin_short)); return; }
                field.setText("");
                send(v);
        }
    }

    void cancelEdit() {
        if (editing == E_PIN) { showForm(3); return; }
        if (editing == E_IBAN || editing == E_NAME || editing == E_LABEL) { a.show(MainActivity.PICK); return; }
        showForm(editing == E_AMOUNT ? 1 : 2);
    }

    /** "12,5" or "12.50" -> "12.50"; null if not a positive amount with at most two decimals. */
    static String normalise(String v) {
        // the keypad has no comma in number fields: * (or #) stands for it
        v = v.replace(',', '.').replace('*', '.').replace('#', '.').replace(" ", "");
        if (!v.matches("\\d{1,6}(\\.\\d{0,2})?")) return null;
        try {
            BigDecimal b = new BigDecimal(v).setScale(2);
            return b.signum() > 0 ? b.toPlainString() : null;
        } catch (Exception e) { return null; }
    }

    static boolean ibanOk(String s) {
        if (s.length() < 15 || s.length() > 34 || !s.matches("[A-Z]{2}\\d{2}[A-Z0-9]+")) return false;
        String r = s.substring(4) + s.substring(0, 4);
        int mod = 0;
        for (char c : r.toCharArray()) {
            String d = Character.isDigit(c) ? String.valueOf(c) : String.valueOf(c - 'A' + 10);
            for (char x : d.toCharArray()) mod = (mod * 10 + (x - '0')) % 97;
        }
        return mod == 1;
    }

    static String mask(String iban) {
        if (iban == null || iban.length() < 8) return iban == null ? "" : iban;
        return iban.substring(0, 4) + " •• " + iban.substring(iban.length() - 4);
    }

    // --- sending

    void send(String pin) {
        if (busy) return;
        busy = true;
        a.notice(s(R.string.sending));
        final Api api = a.api;
        final JSONObject body = new JSONObject();
        try {
            body.put("from", from).put("iban", toIban).put("name", toName).put("amount", amount)
                .put("description", desc).put("pin", pin).put("idem", idem);
        } catch (Exception ignored) { }
        a.bg.execute(() -> {
            try {
                JSONObject r = api.json("/v1/transfer", body);
                a.runOnUiThread(() -> {
                    busy = false; done = true;
                    String mark = "paid".equals(r.optString("mode")) ? "✓ " : "⏳ ";
                    a.notice(mark + r.optString("message") + "\n\n" + s(R.string.dot_back));
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> {
                    busy = false;
                    if (e instanceof Api.ApiError && ((Api.ApiError) e).code == 422) { // wrong PIN: try again
                        edit(E_PIN);
                        a.flash(e.getMessage());
                        return;
                    }
                    // anything else: keep the same idem, so trying again can never pay twice
                    a.notice(errorText(e) + "\n\n" + s(R.string.dot_back_form));
                });
            }
        });
    }

    String errorText(Exception e) {
        if (e instanceof Api.ApiError) {
            int c = ((Api.ApiError) e).code;
            if (c == 401) return s(R.string.no_access);
            if (c == 403 && e.getMessage() != null && e.getMessage().startsWith("HTTP")) return s(R.string.blocked_by_access);
            return e.getMessage();
        }
        return s(R.string.no_connection_check);
    }

    // --- dictation: hold 1, speak, release

    void startDictation() {
        if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            return;
        }
        recFile = new File(a.getCacheDir(), "dictate.m4a");
        try {
            rec = new android.media.MediaRecorder();
            rec.setAudioSource(android.media.MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC);
            rec.setAudioSamplingRate(16000);
            rec.setAudioChannels(1);
            rec.setAudioEncodingBitRate(32000);
            rec.setMaxDuration((int) MAX_RECORD);
            rec.setOnInfoListener((r, what, extra) -> {
                if (what == android.media.MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) finishDictation();
            });
            rec.setOutputFile(recFile.getPath());
            rec.prepare();
            rec.start();
        } catch (Exception e) {
            if (rec != null) rec.release();
            rec = null;
            form.status(s(R.string.mic_unavailable));
            return;
        }
        recStart = SystemClock.elapsedRealtime();
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        a.notice(s(R.string.speak_now));
        a.mode = MainActivity.RECORD;
    }

    boolean recording() { return rec != null; }

    void finishDictation() {
        if (rec == null) return;
        long ms = SystemClock.elapsedRealtime() - recStart;
        boolean ok = true;
        try { rec.stop(); } catch (Exception e) { ok = false; }
        rec.release();
        rec = null;
        a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        final File f = recFile;
        if (!ok || ms < 700) {
            if (!f.delete()) f.deleteOnExit();
            showForm(0);
            form.status(s(R.string.too_short));
            return;
        }
        a.notice(s(R.string.understanding));
        final Api api = a.api;
        a.bg.execute(() -> {
            JSONObject r = null;
            Exception err = null;
            try { r = api.dictate(f, from); } catch (Exception e) { err = e; }
            if (!f.delete()) f.deleteOnExit();
            final JSONObject res = r;
            final Exception fail = err;
            a.runOnUiThread(() -> {
                if (res == null) { showForm(0); form.status(fail instanceof Api.ApiError ? s(R.string.transcribe_failed) : s(R.string.no_connection)); return; }
                apply(res);
            });
        });
    }

    /** Fill the form from what the server understood. */
    void apply(JSONObject p) {
        if (!p.optString("amount").isEmpty()) amount = p.optString("amount");
        if (!p.optString("description").isEmpty()) desc = p.optString("description");
        if (!p.optString("iban").isEmpty()) {
            toIban = p.optString("iban");
            toName = p.optString("name");
            known = p.optBoolean("known");
            own = false;
            if (payees != null) for (int i = 0; i < payees.length(); i++) {
                JSONObject x = payees.optJSONObject(i);
                if (x != null && toIban.equals(x.optString("iban"))) own = x.optBoolean("own");
            }
        }
        changed();
        String said = p.optString("text");
        JSONArray notes = p.optJSONArray("notes");
        String note = notes != null && notes.length() > 0 ? notes.optString(0) : "";
        JSONArray cands = p.optJSONArray("candidates");
        if (cands != null && cands.length() > 0 && toIban.isEmpty()) {
            openPick(cands);
            pick.status(s(R.string.which_one));
            return;
        }
        if (!toIban.isEmpty() && toName.isEmpty()) { edit(E_NAME); return; }
        showForm(toIban.isEmpty() ? 0 : amount.isEmpty() ? 1 : 3);
        form.status(!note.isEmpty() ? note : said.isEmpty() ? "" : "“" + said + "”");
    }

    // --- keys (called by the activity for the transfer screens)

    boolean onKeyDown(int c, KeyEvent e) {
        switch (a.mode) {
            case MainActivity.FORM:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: form.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: form.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: activate(); return true;
                    case KeyEvent.KEYCODE_1: e.startTracking(); return true;
                    case KeyEvent.KEYCODE_BACK: a.show(MainActivity.ACCOUNTS); return true;
                }
                return false;
            case MainActivity.PICK:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: pick.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: pick.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: picked(); return true;
                    case KeyEvent.KEYCODE_BACK: showForm(0); return true;
                }
                if (c >= KeyEvent.KEYCODE_2 && c <= KeyEvent.KEYCODE_9) { jump(c - KeyEvent.KEYCODE_0); return true; }
                if (c == KeyEvent.KEYCODE_0) { label(); return true; }
                return false;
            case MainActivity.EDIT:
                if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { confirmEdit(); return true; }
                if (c == KeyEvent.KEYCODE_BACK && field.getText().length() == 0) { cancelEdit(); return true; }
                return false;
            case MainActivity.RECORD:
                return true; // swallow keys while recording; releasing 1 ends it
            case MainActivity.DONE:
                if (busy) return true;
                if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER || c == KeyEvent.KEYCODE_BACK) {
                    if (done) { a.show(MainActivity.ACCOUNTS); a.loadAccounts(); } else showForm(3);
                    return true;
                }
                return true;
        }
        return false;
    }

    void abort() {
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignored) { }
            rec.release();
            rec = null;
            if (recFile != null && !recFile.delete()) recFile.deleteOnExit();
        }
    }
}
