package com.repunkt.bank;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import com.repunkt.ui.Ui;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Bank: balances and transactions of your own accounts, read through our own repunkt-bank server.
 *
 * Holders: you (private and joint accounts) first, then each company you manage, with the euro total.
 * Dot opens the holder's accounts, * refreshes, Back closes.
 * Accounts: up/down, Dot opens the transactions, Back returns to the holders.
 * Transactions: up/down, older ones load when you reach the bottom, Back returns to the accounts.
 * Transfer: # on an account (or its transactions) opens the form; holding 1 dictates it instead.
 * See Transfer.java.
 *
 * Privacy: the window is secure (no screenshots, blank in the app switcher), the app is not kept in
 * recents and closes itself after a minute without a key press or when it leaves the screen, so
 * balances never linger on the phone.
 */
public class MainActivity extends Activity {
    static final int HOLDERS = 0, ACCOUNTS = 1, TX = 2, EMPTY = 3, FORM = 4, PICK = 5, EDIT = 6, RECORD = 7, DONE = 8;
    static final long IDLE_MS = 60_000;
    /** false only for a local test build that needs screenshots */
    static final boolean SECURE = true;

    final ExecutorService bg = Executors.newSingleThreadExecutor();
    final Handler h = new Handler();
    final Runnable idle = this::finish;
    Api api;
    Ui.Rows holders, accounts, txs;
    TextView notice;
    Transfer transfer;
    int mode = HOLDERS;

    JSONArray all = new JSONArray(); // every account, as the server sorted them (by holder)
    long holder;                     // open holder (bunq user id)

    long account;            // open account id
    String accountLine = ""; // its name and balance, shown along the bottom
    long older;              // id of the oldest loaded transaction, for the next page
    boolean loading, atEnd;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (SECURE) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        holders = new Ui.Rows(this);
        accounts = new Ui.Rows(this);
        txs = new Ui.Rows(this);
        holders.rightBelow = true;
        accounts.rightBelow = true;
        txs.rightBelow = true;
        notice = new TextView(this);
        notice.setTypeface(Ui.FONT);
        notice.setTextSize(TypedValue.COMPLEX_UNIT_PX, 20 * Ui.scale(this));
        notice.setTextColor(Ui.DIM);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(16, 16, 16, 16);
        transfer = new Transfer(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(holders);
        root.addView(accounts);
        root.addView(txs);
        root.addView(transfer.form);
        root.addView(transfer.pick);
        root.addView(transfer.box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(notice, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        show(HOLDERS);
    }

    @Override public void onRequestPermissionsResult(int c, String[] p, int[] r) { connect(); }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        notice.setBackgroundColor(Ui.BG);
        transfer.box.setBackgroundColor(Ui.BG);
        poke();
        connect();
    }

    @Override protected void onStop() {
        super.onStop();
        transfer.abort();
        finish(); // never leave balances behind in memory or on screen
    }

    @Override protected void onDestroy() {
        h.removeCallbacks(idle);
        bg.shutdownNow();
        super.onDestroy();
    }

    /** Restart the idle timer. */
    void poke() {
        h.removeCallbacks(idle);
        h.postDelayed(idle, IDLE_MS);
    }

    void connect() {
        api = Api.load(this);
        if (api == null) { notice.setText(getString(R.string.not_set_up, Api.FILE)); show(EMPTY); return; }
        if (mode == EMPTY) show(HOLDERS);
        if (mode == HOLDERS || mode == ACCOUNTS) loadAccounts();
    }

    void show(int m) {
        mode = m;
        holders.setVisibility(m == HOLDERS ? View.VISIBLE : View.GONE);
        accounts.setVisibility(m == ACCOUNTS ? View.VISIBLE : View.GONE);
        txs.setVisibility(m == TX ? View.VISIBLE : View.GONE);
        transfer.form.setVisibility(m == FORM ? View.VISIBLE : View.GONE);
        transfer.pick.setVisibility(m == PICK ? View.VISIBLE : View.GONE);
        transfer.box.setVisibility(m == EDIT ? View.VISIBLE : View.GONE);
        notice.setVisibility(m == EMPTY || m == RECORD || m == DONE ? View.VISIBLE : View.GONE);
        // Outside the text field the keyboard must not stay connected to it, or the MP02 keyboard
        // takes keys such as * and # before the app sees them.
        android.view.inputmethod.InputMethodManager imm =
            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        boolean editing = m == EDIT;
        transfer.field.setFocusable(editing);
        transfer.field.setFocusableInTouchMode(editing);
        if (editing) {
            transfer.field.requestFocus();
            imm.restartInput(transfer.field);
            transfer.field.showKeyboard();
            return;
        }
        transfer.field.hideKeyboard();
        View f = m == HOLDERS ? holders : m == ACCOUNTS ? accounts : m == TX ? txs : m == FORM ? transfer.form : m == PICK ? transfer.pick : notice;
        f.setFocusable(true);
        f.requestFocus();
        imm.restartInput(f);
    }

    /** A full-screen message (sending, result, recording). */
    void notice(String text) {
        notice.setText(text);
        show(DONE);
    }

    void flash(String text) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show();
    }

    /** Open the transfer form for the focused account (accounts list) or the open account (transactions). */
    boolean startTransfer() {
        long id = 0;
        String name = "";
        if (mode == ACCOUNTS) {
            Ui.Item cur = accounts.current();
            if (cur == null || !(cur.tag instanceof Long)) return false;
            id = (Long) cur.tag;
            name = cur.text;
        } else if (mode == TX) {
            id = account;
            name = accountLine;
        } else return false;
        boolean canPay = false;
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && o.optLong("id") == id) { canPay = o.optBoolean("can_pay"); name = o.optString("name"); }
        }
        if (!canPay) { (mode == TX ? txs : accounts).status(getString(R.string.cannot_pay)); return false; }
        transfer.start(id, name);
        return true;
    }

    // --- loading

    String errorText(Exception e) {
        if (e instanceof Api.ApiError) {
            int c = ((Api.ApiError) e).code;
            if (c == 401) return getString(R.string.no_access);
            if (c == 403) return getString(R.string.blocked_by_access);
            if (c == 502) return getString(R.string.bank_unreachable);
            return e.getMessage();
        }
        return getString(R.string.no_connection);
    }

    void loadAccounts() {
        if (loading) return;
        loading = true;
        final Ui.Rows shown = mode == ACCOUNTS ? accounts : holders;
        if (shown.size() == 0) shown.status(getString(R.string.loading));
        final Api a = api;
        bg.execute(() -> {
            try {
                JSONArray arr = a.accounts().optJSONArray("accounts");
                final JSONArray got = arr == null ? new JSONArray() : arr;
                runOnUiThread(() -> {
                    loading = false;
                    all = got;
                    holders.hint = getString(R.string.hint_holders);
                    holders.set(holderItems(), holders.selected());
                    holders.status(all.length() == 0 ? getString(R.string.no_accounts) : "");
                    if (mode == ACCOUNTS) {
                        accounts.set(accountItems(holder), accounts.selected());
                        accounts.status("");
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> { loading = false; shown.status(errorText(e)); });
            }
        });
    }

    String holderLabel(JSONObject o) {
        return o.optBoolean("own") ? getString(R.string.own_holder) : o.optString("holder");
    }

    /** One row per holder, in the server's order, with the euro total and the number of accounts. */
    List<Ui.Item> holderItems() {
        List<Ui.Item> out = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        List<BigDecimal> totals = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            long id = o.optLong("holder_id");
            int k = ids.indexOf(id);
            if (k < 0) {
                ids.add(id); totals.add(BigDecimal.ZERO); counts.add(0); names.add(holderLabel(o));
                k = ids.size() - 1;
            }
            counts.set(k, counts.get(k) + 1);
            JSONObject bal = o.optJSONObject("balance");
            if (bal != null && "EUR".equals(bal.optString("currency"))) {
                try { totals.set(k, totals.get(k).add(new BigDecimal(bal.optString("value")))); } catch (Exception ignored) { }
            }
        }
        for (int k = 0; k < ids.size(); k++) {
            Ui.Item it = new Ui.Item(names.get(k),
                getResources().getQuantityString(R.plurals.accounts, counts.get(k), counts.get(k)), ids.get(k));
            it.right = money(totals.get(k).toPlainString(), "EUR", false);
            out.add(it);
        }
        return out;
    }

    void openHolder() {
        Ui.Item cur = holders.current();
        if (cur == null || !(cur.tag instanceof Long)) return;
        holder = (Long) cur.tag;
        accounts.hint = getString(R.string.hash_transfer) + " · " + cur.text;
        accounts.set(accountItems(holder), 0);
        accounts.status("");
        show(ACCOUNTS);
    }

    /** The accounts of one holder, in the server's order (current accounts first, oldest first). */
    List<Ui.Item> accountItems(long holderId) {
        List<Ui.Item> out = new ArrayList<>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null || o.optLong("holder_id") != holderId) continue;
            String kind = o.optString("kind");
            JSONObject bal = o.optJSONObject("balance");
            String sub = kindLabel(kind);
            if (o.optBoolean("shared") && !"joint".equals(kind)) sub += " · " + getString(R.string.shared);
            Ui.Item it = new Ui.Item(o.optString("name"), sub, o.optLong("id"));
            it.right = bal == null ? "" : money(bal.optString("value"), bal.optString("currency"), false);
            out.add(it);
        }
        return out;
    }

    String kindLabel(String kind) {
        switch (kind) {
            case "bank": return getString(R.string.kind_bank);
            case "joint": return getString(R.string.kind_joint);
            case "savings": return getString(R.string.kind_savings);
            default: return getString(R.string.kind_external);
        }
    }

    void openAccount() {
        Ui.Item cur = accounts.current();
        if (cur == null || !(cur.tag instanceof Long)) return;
        account = (Long) cur.tag;
        accountLine = cur.text + "  " + (cur.right == null ? "" : cur.right);
        older = 0;
        atEnd = false;
        txs.hint = accountLine;
        txs.set(new ArrayList<>(), 0);
        show(TX);
        loadTx(false);
    }

    void loadTx(boolean more) {
        if (loading || (more && atEnd)) return;
        loading = true;
        txs.status(getString(R.string.loading));
        final Api a = api;
        final long acc = account, before = more ? older : 0;
        bg.execute(() -> {
            try {
                JSONArray arr = a.transactions(acc, before).optJSONArray("tx");
                if (arr == null) arr = new JSONArray();
                final List<Ui.Item> page = new ArrayList<>();
                long last = 0;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    JSONObject am = o.optJSONObject("amount");
                    String who = o.optString("counterpart");
                    if (who.isEmpty()) who = getString(R.string.unknown_party);
                    String desc = o.optString("description").replace('\n', ' ').trim();
                    String sub = date(o.optString("date")) + (desc.isEmpty() ? "" : " · " + desc);
                    Ui.Item it = new Ui.Item(who, sub, o.optLong("id"));
                    it.right = am == null ? "" : money(am.optString("value"), am.optString("currency"), true);
                    page.add(it);
                    last = o.optLong("id");
                }
                final long lastId = last;
                final int n = arr.length();
                runOnUiThread(() -> {
                    loading = false;
                    if (acc != account || mode != TX) return; // left the account meanwhile
                    List<Ui.Item> all = more ? txs.items() : new ArrayList<>();
                    int keep = more ? txs.selected() : 0;
                    all.addAll(page);
                    if (lastId > 0) older = lastId;
                    if (n < 20) atEnd = true;
                    txs.set(all, keep);
                    txs.status(all.isEmpty() ? getString(R.string.no_tx) : more && n == 0 ? getString(R.string.end_of_list) : "");
                });
            } catch (Exception e) {
                runOnUiThread(() -> { loading = false; txs.status(errorText(e)); });
            }
        });
    }

    // --- formatting

    static final DecimalFormat NL = new DecimalFormat("#,##0.00", new DecimalFormatSymbols(new Locale("nl", "NL")));

    /** "1234.5","EUR" -> "1.234,50" (euro without symbol) or "$ 13,31"; signed adds "+" for incoming. */
    static String money(String value, String currency, boolean signed) {
        BigDecimal v;
        try { v = new BigDecimal(value); } catch (Exception e) { return value; }
        String s = NL.format(v.abs());
        if (v.signum() < 0) s = "-" + s;
        else if (signed && v.signum() > 0) s = "+" + s;
        switch (currency) {
            case "EUR": case "": return s;
            case "USD": return "$ " + s;
            case "GBP": return "£ " + s;
            default: return currency + " " + s;
        }
    }

    /** "2026-12-21 18:05" -> "21-12 18:05" */
    static String date(String d) {
        if (d == null || d.length() < 16) return d == null ? "" : d;
        return d.substring(8, 10) + "-" + d.substring(5, 7) + " " + d.substring(11, 16);
    }

    // --- keys

    @Override public boolean onKeyLongPress(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_1) { // hold 1: dictate a transfer
            if (mode == ACCOUNTS || mode == TX) { if (startTransfer()) transfer.startDictation(); return true; }
            if (mode == FORM) { transfer.startDictation(); return true; }
        }
        return super.onKeyLongPress(c, e);
    }

    @Override public boolean onKeyUp(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_1 && transfer.recording()) { transfer.finishDictation(); return true; }
        if (c == KeyEvent.KEYCODE_1 && mode != EDIT) return true;
        return super.onKeyUp(c, e);
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        poke();
        if (mode >= FORM) {
            if (transfer.onKeyDown(c, e)) return true;
            return super.onKeyDown(c, e);
        }
        if (c == KeyEvent.KEYCODE_POUND && (mode == ACCOUNTS || mode == TX)) { startTransfer(); return true; }
        if (c == KeyEvent.KEYCODE_1 && (mode == ACCOUNTS || mode == TX)) { e.startTracking(); return true; }
        switch (mode) {
            case HOLDERS:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: holders.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: holders.move(1); return true;
                    case KeyEvent.KEYCODE_STAR: holders.status(getString(R.string.refreshing)); loadAccounts(); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: openHolder(); return true;
                    case KeyEvent.KEYCODE_BACK: finish(); return true;
                }
                break;
            case ACCOUNTS:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: accounts.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: accounts.move(1); return true;
                    case KeyEvent.KEYCODE_STAR: accounts.status(getString(R.string.refreshing)); loadAccounts(); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: openAccount(); return true;
                    case KeyEvent.KEYCODE_BACK: show(HOLDERS); return true;
                }
                break;
            case TX:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: txs.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (!txs.move(1) || txs.selected() >= txs.size() - 3) loadTx(true);
                        return true;
                    case KeyEvent.KEYCODE_STAR: loadTx(false); return true;
                    case KeyEvent.KEYCODE_BACK: show(ACCOUNTS); return true;
                }
                break;
            case EMPTY:
                if (c == KeyEvent.KEYCODE_BACK) { finish(); return true; }
                break;
        }
        return super.onKeyDown(c, e);
    }
}
