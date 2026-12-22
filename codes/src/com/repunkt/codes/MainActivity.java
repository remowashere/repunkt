package com.repunkt.codes;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Codes: a two-factor authenticator (TOTP and HOTP) in the MP02 menu style.
 *
 * List: up/down move; the focused account shows its current code large, with issuer/account below
 * and the seconds left on the right. Punkt on an HOTP account = next code. # = options for the
 * focused account (rename, delete). * = menu (import from Download, add manually). Back closes.
 *
 * Codes are only on screen while the app is in front: leaving it (Back, another app, screen off)
 * finishes the activity. The window is FLAG_SECURE, so it never shows in screenshots or recents.
 */
public class MainActivity extends Activity {
    static final int LIST = 0, MENU = 1, OPTIONS = 2, EDIT = 3;
    static final int E_NAME = 1, E_SECRET = 2, E_RENAME = 3;

    final Handler h = new Handler();
    Vault vault;
    List<Otp.Account> accounts = new ArrayList<>();
    boolean locked;           // the vault exists but could not be opened: never overwrite it
    boolean asking;           // permission dialog up: do not finish on stop
    boolean importWhenAllowed;
    boolean selftestFailed;

    Ui.Rows list, menu;
    LinearLayout box;
    TextView label;
    Input field;
    int mode = LIST, editing;
    boolean armed;            // Delete pressed once; # again deletes
    String newName = "";      // name typed in the first step of "Add manually"
    long lastConfirm;

    final Runnable tick = new Runnable() {
        @Override public void run() {
            if (mode == LIST) refresh();
            long now = System.currentTimeMillis();
            h.postDelayed(this, 1000 - now % 1000 + 15); // just after each second boundary
        }
    };

    // ---------- lifecycle ----------

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Ui.window(this);
        float k = Ui.scale(this);
        list = new Ui.Rows(this);
        menu = new Ui.Rows(this);
        label = new TextView(this);
        label.setTypeface(Ui.FONT);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * k);
        label.setTextColor(Ui.DIM);
        field = new Input(this, "");
        field.setSaveEnabled(false);     // never put typed secrets into saved instance state
        field.setHintTextColor(Ui.FAINT);
        // the keypad IME may deliver the Punkt as an editor action instead of a key: handle both, once
        field.setOnEditorActionListener((v, action, ev) -> { confirmEdit(); return true; });
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.ROW_X - 4, (int) (Ui.HEAD * k * 0.6f), 8, 12);
        box.addView(label);
        box.addView(field);
        FrameLayout root = new FrameLayout(this);
        root.addView(list);
        root.addView(menu);
        root.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        selftestFailed = !Otp.selfTest();

        vault = new Vault(this);
        try {
            accounts = vault.load();
            Vault.sort(accounts);
        } catch (Exception e) {
            locked = true;
            accounts = new ArrayList<>();
        }
        show(LIST);
        if (locked) { list.status(getString(R.string.locked)); return; }
        // import on start, quietly when there is no file
        if (Import.file().exists()) importFile(false);
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        box.setBackgroundColor(Ui.BG);
        h.removeCallbacks(tick);
        h.post(tick);
    }

    @Override protected void onPause() {
        super.onPause();
        h.removeCallbacks(tick);
    }

    @Override protected void onStop() {
        super.onStop();
        if (!asking) finish(); // codes only while in front
    }

    @Override protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        field.setText("");
        accounts.clear();
        super.onDestroy();
    }

    boolean canReadDownload() {
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        asking = false;
        if (importWhenAllowed) {
            importWhenAllowed = false;
            if (canReadDownload()) importFile(true);
            else list.status(getString(R.string.need_storage));
        }
    }

    // ---------- screens ----------

    void show(int m) {
        mode = m;
        armed = false;
        list.setVisibility(m == LIST ? View.VISIBLE : View.GONE);
        menu.setVisibility(m == MENU || m == OPTIONS ? View.VISIBLE : View.GONE);
        box.setVisibility(m == EDIT ? View.VISIBLE : View.GONE);
        // Outside the text field the keyboard must not stay attached to it, or the MP02 keyboard
        // takes * and # before the app sees them.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        boolean edit = m == EDIT;
        field.setFocusable(edit);
        field.setFocusableInTouchMode(edit);
        if (edit) {
            field.requestFocus();
            imm.restartInput(field);
            field.showKeyboard();
            return;
        }
        field.hideKeyboard();
        View f = m == LIST ? list : menu;
        f.requestFocus();
        imm.restartInput(f);
        if (m == LIST) refresh();
    }

    /** Rebuild the account list. Only the focused row computes and shows a code. */
    void refresh() {
        List<Ui.Item> items = new ArrayList<>();
        int sel = Math.min(list.selected(), Math.max(0, accounts.size() - 1));
        long now = System.currentTimeMillis();
        for (int i = 0; i < accounts.size(); i++) {
            Otp.Account a = accounts.get(i);
            if (i != sel) { items.add(new Ui.Item(a.title(), null, a)); continue; }
            String code;
            try { code = Otp.group(a.code(now)); } catch (RuntimeException e) { code = "------"; }
            String d = a.detail();
            String sub = !a.label.isEmpty() ? (d.isEmpty() ? a.label : a.label + " · " + d) : (d.isEmpty() ? a.title() : d);
            if (a.hotp) sub += " · " + getString(R.string.counter, a.counter);
            Ui.Item it = new Ui.Item(code, sub, a);
            if (!a.hotp) it.right = a.remaining(now) + "s";
            items.add(it);
        }
        if (items.isEmpty()) items.add(new Ui.Item(getString(R.string.empty), getString(R.string.empty_sub), null));
        Otp.Account cur = sel < accounts.size() ? accounts.get(sel) : null;
        list.hint = getString(selftestFailed ? R.string.selftest_failed
                            : cur != null && cur.hotp ? R.string.hint_hotp : R.string.hint_list);
        list.set(items, sel);
    }

    Otp.Account focused() {
        int i = list.selected();
        return i >= 0 && i < accounts.size() ? accounts.get(i) : null;
    }

    /** Put the focus on this account (e.g. after adding or renaming, when the list was re-sorted). */
    void select(Otp.Account a) {
        List<Ui.Item> placeholder = new ArrayList<>();
        for (int j = 0; j < accounts.size(); j++) placeholder.add(new Ui.Item(""));
        list.set(placeholder, Math.max(0, accounts.indexOf(a)));  // refresh() fills in the real rows
    }

    void openMenu() {
        List<Ui.Item> it = new ArrayList<>();
        it.add(new Ui.Item(getString(R.string.import_), getString(R.string.import_sub, Import.NAME), "import"));
        it.add(new Ui.Item(getString(R.string.add), getString(R.string.add_sub), "add"));
        menu.hint = getString(R.string.app_name);
        menu.set(it, 0);
        show(MENU);
    }

    void openOptions() {
        Otp.Account a = focused();
        if (a == null) return;
        List<Ui.Item> it = new ArrayList<>();
        it.add(new Ui.Item(getString(R.string.rename), a.title(), "rename"));
        it.add(new Ui.Item(getString(R.string.delete), a.detail().isEmpty() ? null : a.detail(), "delete"));
        menu.hint = a.title();
        menu.set(it, 0);
        show(OPTIONS);
    }

    void menuChosen() {
        Ui.Item cur = menu.current();
        if (cur == null) return;
        switch ((String) cur.tag) {
            case "import": show(LIST); importFile(true); break;
            case "add": newName = ""; edit(E_NAME); break;
            case "rename": edit(E_RENAME); break;
            case "delete": armDelete(); break;
        }
    }

    void armDelete() {
        armed = true;
        menu.status(getString(R.string.confirm_delete));
    }

    void delete() {
        Otp.Account a = focused();
        if (a == null || locked) { show(LIST); return; }
        int at = accounts.indexOf(a);
        accounts.remove(a);
        if (!save()) { accounts.add(at, a); show(LIST); return; }
        show(LIST);
        list.status(getString(R.string.deleted, a.title()));
    }

    /** Write the vault; on failure tell the user and return false. */
    boolean save() {
        if (locked) { list.status(getString(R.string.locked)); return false; }
        try { vault.save(accounts); return true; }
        catch (Exception e) { list.status(getString(R.string.save_failed)); return false; }
    }

    // ---------- import ----------

    void importFile(boolean asked) {
        if (locked) { list.status(getString(R.string.locked)); return; }
        if (!canReadDownload()) {
            importWhenAllowed = true;
            asking = true;
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
            return;
        }
        File f = Import.file();
        if (!f.isFile()) { if (asked) list.status(getString(R.string.no_file, Import.NAME)); return; }
        Import.Result r;
        try { r = Import.read(f); }
        catch (Exception e) { list.status(getString(R.string.read_failed, Import.NAME)); return; }

        List<Otp.Account> before = new ArrayList<>(accounts);
        int added = 0, dupes = 0;
        Otp.Account first = null;
        for (Otp.Account a : r.accounts) {
            if (Vault.contains(accounts, a)) { dupes++; continue; }
            accounts.add(a);
            added++;
            if (first == null) first = a;
        }
        if (added > 0) {
            Vault.sort(accounts);
            if (!save()) { accounts = before; refresh(); return; } // file kept: nothing lost
        }
        boolean wiped = Import.wipe(f);
        if (first != null) select(first);
        refresh();
        StringBuilder s = new StringBuilder(getString(R.string.imported, added));
        if (dupes > 0) s.append(" · ").append(getString(R.string.already, dupes));
        if (r.unreadable > 0) s.append(" · ").append(getString(R.string.unreadable, r.unreadable));
        if (!wiped) s.append(" · ").append(getString(R.string.not_deleted, Import.NAME));
        list.status(s.toString());
    }

    // ---------- text entry ----------

    void edit(int what) {
        editing = what;
        field.setText("");
        switch (what) {
            case E_NAME:
                label.setText(getString(R.string.name));
                field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
                field.setHint(getString(R.string.name_hint));
                field.setText(newName);
                break;
            case E_SECRET:
                label.setText(getString(R.string.secret_for, newName));
                field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                field.setHint(getString(R.string.secret_hint));
                break;
            case E_RENAME: {
                Otp.Account a = focused();
                label.setText(getString(R.string.rename));
                field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
                field.setHint(a == null ? "" : (a.issuer.isEmpty() ? a.name : a.issuer));
                field.setText(a == null ? "" : a.title());
                break;
            }
        }
        field.setSelection(field.getText().length());
        show(EDIT);
    }

    void confirmEdit() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastConfirm < 400) return;
        lastConfirm = now;
        String v = field.getText().toString().trim();
        switch (editing) {
            case E_NAME:
                if (v.isEmpty()) { flash(R.string.name_needed); return; }
                newName = v;
                edit(E_SECRET);
                return;
            case E_SECRET: {
                byte[] key = Otp.base32(v);
                if (key == null) { flash(R.string.bad_secret); return; }
                if (key.length < 8) { flash(R.string.short_secret); return; }
                field.setText("");
                Otp.Account a = new Otp.Account();
                a.name = newName;
                a.secret = key;
                newName = "";
                if (Vault.contains(accounts, a)) { show(LIST); list.status(getString(R.string.already, 1)); return; }
                accounts.add(a);
                Vault.sort(accounts);
                if (!save()) { accounts.remove(a); show(LIST); return; }
                select(a);
                show(LIST);
                list.status(getString(R.string.added, a.title()));
                return;
            }
            case E_RENAME: {
                Otp.Account a = focused();
                if (a == null) { show(LIST); return; }
                String old = a.label;
                // typing the original name back (or nothing) removes the own label
                a.label = v.isEmpty() || v.equals(a.issuer.isEmpty() ? a.name : a.issuer) ? "" : v;
                Vault.sort(accounts);
                if (!save()) { a.label = old; Vault.sort(accounts); }
                select(a);
                show(LIST);
            }
        }
    }

    void cancelEdit() {
        field.setText("");
        if (editing == E_SECRET) { edit(E_NAME); return; }
        newName = "";
        show(LIST);
    }

    void flash(int id) {
        android.widget.Toast.makeText(this, getString(id), android.widget.Toast.LENGTH_SHORT).show();
    }

    // ---------- keys ----------

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        boolean center = c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER;
        switch (mode) {
            case LIST:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: if (list.move(-1)) refresh(); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: if (list.move(1)) refresh(); return true;
                    case KeyEvent.KEYCODE_POUND: openOptions(); return true;
                    case KeyEvent.KEYCODE_STAR: openMenu(); return true;
                    case KeyEvent.KEYCODE_BACK: finish(); return true;
                }
                if (center) {
                    Otp.Account a = focused();
                    if (a == null) { openMenu(); return true; }
                    if (a.hotp) {
                        a.counter++;
                        if (!save()) a.counter--;
                        refresh();
                    }
                    return true;
                }
                return super.onKeyDown(c, e);
            case MENU:
            case OPTIONS:
                if (c == KeyEvent.KEYCODE_POUND && mode == OPTIONS) {
                    Ui.Item cur = menu.current();
                    if (cur != null && "delete".equals(cur.tag)) { if (armed) delete(); else armDelete(); }
                    return true;
                }
                if (armed) { armed = false; menu.status(""); }
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: menu.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: menu.move(1); return true;
                    case KeyEvent.KEYCODE_BACK: show(LIST); return true;
                    case KeyEvent.KEYCODE_STAR: if (mode == MENU) show(LIST); return true;
                }
                if (center) { menuChosen(); return true; }
                return super.onKeyDown(c, e);
            case EDIT:
                if (center) { confirmEdit(); return true; }
                if (c == KeyEvent.KEYCODE_BACK && field.getText().length() == 0) { cancelEdit(); return true; }
                return super.onKeyDown(c, e);
        }
        return super.onKeyDown(c, e);
    }
}
