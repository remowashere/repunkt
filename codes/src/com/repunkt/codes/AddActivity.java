package com.repunkt.codes;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.WindowManager;
import com.repunkt.ui.Ui;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lets another repunkt app (Dock, the on-device web server) hand Codes new accounts.
 *
 * Contract (see README): action com.repunkt.codes.ADD, guarded by the signature permission
 * com.repunkt.codes.permission.ADD; extra "uri" = one otpauth://totp|hotp/… or one
 * otpauth-migration://offline?data=… link. The phone shows "Add N accounts?" with the names;
 * Punkt adds, Back cancels. Result: RESULT_OK + int "added", or RESULT_CANCELED + String "error".
 * Secrets never go back to the caller.
 */
public class AddActivity extends Activity {
    static final int MAX_URI = 64 * 1024;

    Ui.Rows rows;
    final List<Otp.Account> fresh = new ArrayList<>();
    boolean decided;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Ui.window(this);
        rows = new Ui.Rows(this);
        setContentView(rows);

        String uri = getIntent().getStringExtra("uri");
        if (uri == null || uri.trim().isEmpty()) { fail("missing uri"); return; }
        if (uri.length() > MAX_URI) { fail("uri too long"); return; }

        List<Otp.Account> parsed = new ArrayList<>();
        try {
            if (uri.trim().toLowerCase(Locale.ROOT).startsWith("otpauth-migration:")) {
                int[] skipped = {0};
                parsed.addAll(Otp.parseMigration(uri, skipped));
            } else {
                parsed.add(Otp.parseUri(uri));
            }
        } catch (RuntimeException e) {
            fail("unreadable: " + e.getMessage()); // parser messages never contain the secret
            return;
        }
        if (parsed.isEmpty()) { fail("no usable accounts"); return; }

        List<Otp.Account> stored;
        try { stored = new Vault(this).load(); }
        catch (Exception e) { fail("vault locked"); return; }
        for (Otp.Account a : parsed) if (!Vault.contains(stored, a) && !Vault.contains(fresh, a)) fresh.add(a);

        List<Ui.Item> items = new ArrayList<>();
        int dupes = parsed.size() - fresh.size();
        if (fresh.isEmpty()) {
            items.add(new Ui.Item(getString(R.string.nothing_new), getString(R.string.already, dupes), null));
        } else {
            String sub = dupes > 0 ? getString(R.string.already, dupes) : getString(R.string.app_name);
            items.add(new Ui.Item(getResources().getQuantityString(R.plurals.add_n, fresh.size(), fresh.size()), sub, null));
            for (Otp.Account a : fresh) items.add(new Ui.Item(a.title(), a.detail().isEmpty() ? null : a.detail(), a));
        }
        rows.hint = getString(R.string.hint_add);
        rows.set(items, 0);
        rows.requestFocus();
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
    }

    @Override protected void onStop() {
        super.onStop();
        if (!decided) fail("cancelled"); // left without an answer: treat as cancel
    }

    void fail(String why) {
        decided = true;
        setResult(RESULT_CANCELED, new Intent().putExtra("error", why));
        finish();
    }

    void add() {
        decided = true;
        if (fresh.isEmpty()) { setResult(RESULT_OK, new Intent().putExtra("added", 0)); finish(); return; }
        try {
            // read again right before writing, so nothing stored meanwhile is lost
            Vault v = new Vault(this);
            List<Otp.Account> stored = v.load();
            int added = 0;
            for (Otp.Account a : fresh) if (!Vault.contains(stored, a)) { stored.add(a); added++; }
            Vault.sort(stored);
            if (added > 0) v.save(stored);
            setResult(RESULT_OK, new Intent().putExtra("added", added));
            android.widget.Toast.makeText(this, getString(R.string.imported, added), android.widget.Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            setResult(RESULT_CANCELED, new Intent().putExtra("error", "could not save"));
        }
        fresh.clear();
        finish();
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        switch (c) {
            case KeyEvent.KEYCODE_DPAD_UP: rows.move(-1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: rows.move(1); return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
                if (!decided) add();
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (!decided) fail("cancelled");
                return true;
        }
        return super.onKeyDown(c, e);
    }
}
