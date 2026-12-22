package com.repunkt.contacts;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.Contacts;
import android.provider.ContactsContract.Intents.Insert;
import android.text.InputType;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.repunkt.ui.Input;
import com.repunkt.ui.Ui;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Contacts: the phone's address book (iCloud via DAVx5) in the MP02 menu style.
 *
 * List    up/down move, Punkt opens, 0–9 keypad search (names by T9, numbers by digits),
 *         * clears the search, Back deletes a digit (or leaves), # new contact, Call key calls.
 * Detail  Punkt on a number calls, # on a number texts, Call key calls the default number;
 *         rows for favourite, Edit and Delete (Delete asks for # once more).
 * Form    Punkt edits a field, # changes a number's or email's type, Save writes it.
 *
 * Other apps can use it too: show a contact (VIEW), add one (INSERT, INSERT_OR_EDIT, e.g. "add this
 * number" from a dialer) and pick a contact or a number (PICK / GET_CONTENT).
 */
public class MainActivity extends Activity {
    static final int LIST = 0, DETAIL = 1, FORM = 2, FIELD = 3;
    // what we were started for
    static final int P_NORMAL = 0, P_PICK_PHONE = 1, P_PICK_CONTACT = 2, P_ADD_TO = 3;
    static final int MAX_PHONES = 5, MAX_EMAILS = 3;
    static final int[] PHONE_TYPES = {Phone.TYPE_MOBILE, Phone.TYPE_HOME, Phone.TYPE_WORK, Phone.TYPE_MAIN, Phone.TYPE_OTHER};
    static final int[] EMAIL_TYPES = {Email.TYPE_HOME, Email.TYPE_WORK, Email.TYPE_OTHER};

    int screen = LIST, purpose = P_NORMAL;
    boolean oneShot;              // started for a single contact or insert: leave when that is done
    Intent extrasFrom;            // the INSERT / INSERT_OR_EDIT intent whose number, name, email we add

    Ui.Rows list, detail, form;
    LinearLayout box;
    TextView label;
    Input field;
    final Handler h = new Handler();
    final ExecutorService io = Executors.newSingleThreadExecutor();

    List<Store.Person> all = new ArrayList<>();
    boolean loaded;
    String q = "";                // typed search digits

    Store.Card card;              // the contact on the detail screen
    long deleteArmed;             // when Delete was pressed once

    Store.Draft draft;            // the contact in the form
    String formAccount;           // where a new contact will go, for the Save row
    long discardArmed;
    Object editing;               // "given", "family" or a Store.Field
    boolean editingNew;           // the field was just added: cancelling removes it
    long lastConfirm;
    boolean handled;              // the starting intent was acted on (only once)

    final ContentObserver observer = new ContentObserver(h) {
        @Override public void onChange(boolean self) { h.removeCallbacks(reload); h.postDelayed(reload, 1000); }
    };
    final Runnable reload = this::load;

    // ------------------------------------------------------------------ lifecycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.window(this);
        float k = Ui.scale(this);
        list = new Ui.Rows(this);
        detail = new Ui.Rows(this);
        form = new Ui.Rows(this);
        label = new TextView(this);
        label.setTypeface(Ui.FONT);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, 18 * k);
        label.setTextColor(Ui.DIM);
        field = new Input(this, "");
        field.setHintTextColor(Ui.FAINT);
        // the keypad IME may send Punkt as an editor action instead of a key: same as the key, once
        field.setOnEditorActionListener((v, action, ev) -> { confirmField(); return true; });
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.ROW_X - 4, (int) (Ui.HEAD * k * 0.6f), 8, 12);
        box.addView(label);
        box.addView(field);
        FrameLayout root = new FrameLayout(this);
        root.addView(list);
        root.addView(detail);
        root.addView(form);
        root.addView(box);
        setContentView(root);
        show(LIST);
        if (!allowed()) requestPermissions(new String[]{Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS, Manifest.permission.CALL_PHONE}, 1);
        else { load(); handle(getIntent()); }
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        load();
        if (allowed()) handle(getIntent());
        else refreshList();
    }

    boolean allowed() {
        return checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED;
    }

    @Override protected void onStart() {
        super.onStart();
        if (allowed()) getContentResolver().registerContentObserver(Contacts.CONTENT_URI, true, observer);
    }

    @Override protected void onStop() {
        super.onStop();
        try { getContentResolver().unregisterContentObserver(observer); } catch (Exception ignored) { }
        h.removeCallbacks(reload);
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.window(this);
        if (loaded) load();
    }

    @Override protected void onDestroy() { io.shutdownNow(); super.onDestroy(); }

    /** Run off the UI thread (ignored once the activity is gone). */
    void bg(Runnable r) { try { io.execute(r); } catch (Exception ignored) { } }

    /** Read the light list in the background, then redraw. */
    void load() {
        if (!allowed()) return;
        bg(() -> {
            List<Store.Person> got;
            try { got = Store.all(getContentResolver()); } catch (Exception e) { got = new ArrayList<>(); }
            final List<Store.Person> g = got;
            runOnUiThread(() -> { all = g; loaded = true; refreshList(); });
        });
    }

    // ------------------------------------------------------------------ incoming intents

    void handle(Intent i) {
        if (handled || i == null || i.getAction() == null) return;
        handled = true;
        String a = i.getAction();
        String type = i.resolveType(this);
        if (type == null) type = "";
        switch (a) {
            case Intent.ACTION_PICK: case Intent.ACTION_GET_CONTENT:
                purpose = type.contains("phone") ? P_PICK_PHONE : P_PICK_CONTACT;
                refreshList();
                break;
            case Intent.ACTION_VIEW:
                if (type.startsWith("vnd.android.cursor.dir")) break; // the list
                oneShot = true;
                final Uri u = i.getData();
                bg(() -> {
                    long id = Store.resolve(getContentResolver(), u);
                    runOnUiThread(() -> { if (id > 0) openCard(id, 0); else { oneShot = false; list.status(getString(R.string.not_found)); } });
                });
                break;
            case Intent.ACTION_INSERT:
                oneShot = true;
                extrasFrom = i;
                newContact();
                break;
            case Intent.ACTION_INSERT_OR_EDIT:
                purpose = P_ADD_TO;
                extrasFrom = i;
                refreshList();
                break;
            case "com.android.contacts.action.SHOW_OR_CREATE_CONTACT": {
                Uri d = i.getData();
                if (d == null) break;
                final String scheme = d.getScheme(), what = d.getSchemeSpecificPart();
                oneShot = true;
                bg(() -> {
                    long id = "mailto".equals(scheme) ? Store.byEmail(getContentResolver(), what) : Store.byNumber(getContentResolver(), what);
                    runOnUiThread(() -> {
                        if (id > 0) { openCard(id, 0); return; }
                        Intent x = new Intent();
                        x.putExtra("mailto".equals(scheme) ? Insert.EMAIL : Insert.PHONE, what);
                        extrasFrom = x;
                        newContact();
                    });
                });
                break;
            }
        }
    }

    /** Add the name, numbers and emails an INSERT-style intent carries to the draft (no duplicates). */
    void applyExtras(Store.Draft d) {
        Intent i = extrasFrom;
        if (i == null) return;
        String name = i.getStringExtra(Insert.NAME);
        if (name != null && !name.trim().isEmpty() && d.given.isEmpty() && d.family.isEmpty()) {
            String n = name.trim();
            int sp = n.lastIndexOf(' ');
            if (sp < 0) d.given = n; else { d.given = n.substring(0, sp).trim(); d.family = n.substring(sp + 1); }
            d.dirty = true;
        }
        extraField(d.phones, true, i, Insert.PHONE, Insert.PHONE_TYPE);
        extraField(d.phones, true, i, Insert.SECONDARY_PHONE, Insert.SECONDARY_PHONE_TYPE);
        extraField(d.phones, true, i, Insert.TERTIARY_PHONE, Insert.TERTIARY_PHONE_TYPE);
        extraField(d.emails, false, i, Insert.EMAIL, Insert.EMAIL_TYPE);
        extraField(d.emails, false, i, Insert.SECONDARY_EMAIL, Insert.SECONDARY_EMAIL_TYPE);
        for (Store.Field f : d.phones) if (f.changed()) d.dirty = true;
        for (Store.Field f : d.emails) if (f.changed()) d.dirty = true;
    }

    void extraField(List<Store.Field> to, boolean phone, Intent i, String key, String typeKey) {
        Object v = i.getExtras() == null ? null : i.getExtras().get(key);
        if (v == null || v.toString().trim().isEmpty()) return;
        String value = v.toString().trim();
        for (Store.Field f : to) {
            boolean same = phone ? T9.phone(f.value).equals(T9.phone(value)) : f.value.equalsIgnoreCase(value);
            if (same) return;
        }
        Store.Field f = new Store.Field();
        f.value = value;
        f.type = f.origType = phone ? Phone.TYPE_MOBILE : Email.TYPE_HOME;
        Object t = i.getExtras().get(typeKey);
        if (t instanceof Integer) f.type = (Integer) t;
        else if (t instanceof String && !((String) t).isEmpty()) { f.type = phone ? Phone.TYPE_CUSTOM : Email.TYPE_CUSTOM; f.label = (String) t; }
        f.origType = -1; // counts as a change
        to.add(f);
    }

    // ------------------------------------------------------------------ screens

    void show(int s) {
        screen = s;
        list.setVisibility(s == LIST ? View.VISIBLE : View.GONE);
        detail.setVisibility(s == DETAIL ? View.VISIBLE : View.GONE);
        form.setVisibility(s == FORM ? View.VISIBLE : View.GONE);
        box.setVisibility(s == FIELD ? View.VISIBLE : View.GONE);
        // Outside the text field the keyboard must not stay connected to it, or the MP02 keyboard
        // takes keys such as * and # before the app sees them.
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        boolean editing = s == FIELD;
        field.setFocusable(editing);
        field.setFocusableInTouchMode(editing);
        if (editing) {
            field.requestFocus();
            imm.restartInput(field);
            field.showKeyboard();
            return;
        }
        field.hideKeyboard();
        View f = s == LIST ? list : s == DETAIL ? detail : form;
        f.setFocusable(true);
        f.requestFocus();
        imm.restartInput(f);
    }

    // ------------------------------------------------------------------ list

    void refreshList() {
        List<Ui.Item> r = new ArrayList<>();
        boolean picking = purpose == P_PICK_PHONE || purpose == P_PICK_CONTACT;
        if (!allowed()) {
            r.add(new Ui.Item(getString(R.string.no_access), getString(R.string.no_access_sub), "ask"));
            list.hint = "";
            list.set(r, 0);
            return;
        }
        if (q.isEmpty() && !picking) {
            String num = purpose == P_ADD_TO && extrasFrom != null ? extrasFrom.getStringExtra(Insert.PHONE) : null;
            if (num != null) r.add(new Ui.Item(getString(R.string.new_with, num), getString(R.string.add_to_hint), "new"));
            else r.add(new Ui.Item(getString(R.string.new_contact), null, "new"));
        }
        if (!loaded) r.add(new Ui.Item(getString(R.string.loading)));
        else {
            List<Ui.Item> byNumber = new ArrayList<>();
            for (Store.Person p : all) {
                if (purpose == P_PICK_PHONE && p.phoneCount == 0) continue;
                boolean name = T9.name(p.t9, q);
                boolean number = !name && q.length() >= 3 && p.phones.contains(q);
                if (!name && !number) continue;
                Ui.Item it = new Ui.Item(p.name, p.number != null ? p.number : getString(R.string.no_number), p);
                if (p.starred) it.right = "★";
                (name ? r : byNumber).add(it);
            }
            r.addAll(byNumber);
            if (all.isEmpty()) r.add(new Ui.Item(getString(R.string.no_contacts), picking ? null : getString(R.string.no_contacts_sub), null));
            else if (r.isEmpty() || (r.size() == 1 && "new".equals(r.get(0).tag) && !q.isEmpty()))
                r.add(new Ui.Item(getString(R.string.no_match), getString(R.string.no_match_sub), null));
        }
        list.hint = !q.isEmpty() ? getString(R.string.hint_search, q)
            : getString(picking ? R.string.hint_pick : R.string.hint_list);
        // keep the selection on the same contact across a reload; a new search starts at the top
        Object was = list.current() == null ? null : list.current().tag;
        int sel = 0;
        if (was instanceof Store.Person) for (int i = 0; i < r.size(); i++)
            if (r.get(i).tag instanceof Store.Person && ((Store.Person) r.get(i).tag).id == ((Store.Person) was).id) { sel = i; break; }
        list.set(r, sel);
    }

    void search(String nq) {
        q = nq;
        list.set(new ArrayList<>(), 0); // forget the old selection
        refreshList();
    }

    void chooseInList() {
        Ui.Item it = list.current();
        if (it == null || it.tag == null) return;
        if ("ask".equals(it.tag)) {
            requestPermissions(new String[]{Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS,
                Manifest.permission.CALL_PHONE}, 1);
            return;
        }
        if ("new".equals(it.tag)) { newContact(); return; }
        Store.Person p = (Store.Person) it.tag;
        switch (purpose) {
            case P_PICK_CONTACT:
                done(Contacts.getLookupUri(p.id, p.lookup));
                return;
            case P_ADD_TO:
                bg(() -> {
                    Store.Card k = Store.card(getContentResolver(), p.id);
                    runOnUiThread(() -> {
                        if (k == null) { list.status(getString(R.string.not_found)); load(); return; }
                        card = k;
                        Store.Draft d = Store.draft(k);
                        applyExtras(d);
                        openForm(d);
                    });
                });
                return;
            default:
                openCard(p.id, 0);
        }
    }

    /** Hand the picked contact or number back to the app that asked, and close. */
    void done(Uri u) {
        Intent r = new Intent();
        r.setData(u);
        r.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        setResult(RESULT_OK, r);
        finish();
    }

    // ------------------------------------------------------------------ detail

    /** Rows on the detail screen point at one of these. */
    static final class Row {
        final String kind; // name, phone, email, info, star, edit, delete
        final Store.Entry e;
        Row(String kind, Store.Entry e) { this.kind = kind; this.e = e; }
    }

    void openCard(long id, int select) {
        bg(() -> {
            Store.Card k = Store.card(getContentResolver(), id);
            runOnUiThread(() -> {
                if (k == null) {
                    if (oneShot) { finish(); return; }
                    list.status(getString(R.string.not_found));
                    load();
                    return;
                }
                card = k;
                if (purpose == P_PICK_PHONE && k.phones.size() == 1) {
                    done(ContentUris.withAppendedId(Phone.CONTENT_URI, k.phones.get(0).dataId));
                    return;
                }
                deleteArmed = 0;
                refreshCard(select);
                show(DETAIL);
            });
        });
    }

    void refreshCard(int select) {
        Store.Card k = card;
        List<Ui.Item> r = new ArrayList<>();
        StringBuilder org = new StringBuilder();
        for (Store.Entry o : k.orgs) {
            if (org.length() > 0) org.append(", ");
            org.append(o.value);
            if (o.extra != null && !o.extra.isEmpty()) org.append(" · ").append(o.extra);
        }
        r.add(new Ui.Item(k.name, org.length() > 0 ? org.toString() : null, new Row("name", null)));
        for (int i = 0; i < k.phones.size(); i++) {
            Store.Entry e = k.phones.get(i);
            String sub = phoneType(e.type, e.label);
            if (e.primary && k.phones.size() > 1) sub += " · " + getString(R.string.default_number);
            if (e.value.length() > 13) sub += " · " + e.value; // too long for the large line: show it whole below
            r.add(new Ui.Item(e.value, sub, new Row("phone", e)));
        }
        if (purpose != P_PICK_PHONE) {
            for (Store.Entry e : k.emails) {
                String sub = emailType(e.type, e.label);
                if (e.value.length() > 14) sub += " · " + e.value;
                r.add(new Ui.Item(e.value, sub, new Row("email", e)));
            }
            for (Store.Entry e : k.addresses) {
                String[] lines = e.value.trim().split("\\s*\\n\\s*", 2);
                String rest = lines.length > 1 ? lines[1].replaceAll("\\s*\\n\\s*", ", ") : "";
                r.add(new Ui.Item(lines[0], getString(R.string.address) + (rest.isEmpty() ? "" : " · " + rest), new Row("info", e)));
            }
            for (Store.Entry e : k.events) r.add(new Ui.Item(date(e.value), eventType(e.type, e.label), new Row("info", e)));
            for (Store.Entry e : k.notes) {
                String[] lines = e.value.trim().split("\\s*\\n\\s*", 2);
                r.add(new Ui.Item(lines[0], getString(R.string.note) + (lines.length > 1 ? " · " + lines[1].replace('\n', ' ') : ""), new Row("info", e)));
            }
            r.add(new Ui.Item(getString(k.starred ? R.string.favourite_off : R.string.favourite_on), null, new Row("star", null)));
            r.add(new Ui.Item(getString(R.string.edit), null, new Row("edit", null)));
            r.add(new Ui.Item(getString(R.string.delete), getString(R.string.delete_sub), new Row("delete", null)));
        }
        detail.set(r, select < 0 ? (k.phones.isEmpty() ? 0 : 1) : select);
        detailHint();
    }

    Row row() {
        Ui.Item it = detail.current();
        return it == null ? null : (Row) it.tag;
    }

    void detailHint() {
        Row r = row();
        String kind = r == null ? "" : r.kind;
        detail.hint = getString(purpose == P_PICK_PHONE ? (kind.equals("phone") ? R.string.hint_pick_phone : R.string.hint_detail)
            : kind.equals("phone") ? R.string.hint_phone : kind.equals("email") ? R.string.hint_email : R.string.hint_detail);
        if (purpose == P_PICK_PHONE && !kind.equals("phone")) detail.hint = "";
        detail.nudgeHint();
    }

    void chooseInDetail() {
        Row r = row();
        if (r == null) return;
        switch (r.kind) {
            case "phone":
                if (purpose == P_PICK_PHONE) done(ContentUris.withAppendedId(Phone.CONTENT_URI, r.e.dataId));
                else call(r.e.value);
                break;
            case "email":
                open(new Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", r.e.value, null)));
                break;
            case "star": {
                final long id = card.id;
                final boolean on = !card.starred;
                final int sel = detail.selected();
                bg(() -> {
                    try { Store.star(getContentResolver(), id, on); } catch (Exception ignored) { }
                    runOnUiThread(() -> { openCard(id, sel); load(); });
                });
                break;
            }
            case "edit":
                openForm(Store.draft(card));
                break;
            case "delete":
                armDelete();
                break;
        }
    }

    void armDelete() {
        deleteArmed = SystemClock.uptimeMillis();
        detail.status(getString(R.string.delete_confirm));
    }

    void deleteNow() {
        final Store.Card k = card;
        deleteArmed = 0;
        bg(() -> {
            String err = null;
            try { Store.delete(getContentResolver(), k); } catch (Exception e) { err = e.getMessage(); }
            final String er = err;
            runOnUiThread(() -> {
                if (er != null) { detail.status(getString(R.string.failed, er)); return; }
                if (oneShot) { setResult(RESULT_OK); finish(); return; }
                card = null;
                show(LIST);
                load();
                list.status(getString(R.string.deleted));
            });
        });
    }

    /** The number the Call key dials: the focused one on the detail screen, else the default. */
    String callTarget() {
        if (screen == DETAIL && card != null) {
            Row r = row();
            if (r != null && r.kind.equals("phone")) return r.e.value;
            return card.phones.isEmpty() ? null : card.phones.get(0).value;
        }
        if (screen == LIST && list.current() != null && list.current().tag instanceof Store.Person)
            return ((Store.Person) list.current().tag).number;
        return null;
    }

    void call(String number) {
        if (number == null) { Ui.Rows v = screen == DETAIL ? detail : list; v.status(getString(R.string.no_number)); return; }
        boolean may = checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
        open(new Intent(may ? Intent.ACTION_CALL : Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)));
    }

    void text(String number) {
        open(new Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)));
    }

    void open(Intent i) {
        try { startActivity(i); }
        catch (ActivityNotFoundException | SecurityException e) {
            Ui.Rows v = screen == DETAIL ? detail : screen == FORM ? form : list;
            v.status(getString(R.string.no_app));
        }
    }

    // ------------------------------------------------------------------ form

    void newContact() {
        Store.Draft d = new Store.Draft();
        applyExtras(d);
        openForm(d);
    }

    void openForm(Store.Draft d) {
        draft = d;
        discardArmed = 0;
        formAccount = null;
        if (d.contactId == 0) bg(() -> {
            String[] acc = null;
            try { acc = Store.account(getContentResolver()); } catch (Exception ignored) { }
            final String name = acc == null ? getString(R.string.save_phone_only) : getString(R.string.save_new_sub, acc[1]);
            runOnUiThread(() -> { formAccount = name; if (screen == FORM) refreshForm(form.selected()); });
        });
        refreshForm(0);
        show(FORM);
    }

    void refreshForm(int select) {
        Store.Draft d = draft;
        List<Ui.Item> r = new ArrayList<>();
        r.add(value(d.given, R.string.first_name, "given"));
        r.add(value(d.family, R.string.last_name, "family"));
        for (Store.Field f : d.phones) r.add(fieldItem(f, phoneType(f.type, f.label)));
        if (d.phones.size() < MAX_PHONES) r.add(new Ui.Item(getString(R.string.add_number), null, "addphone"));
        for (Store.Field f : d.emails) r.add(fieldItem(f, emailType(f.type, f.label)));
        if (d.emails.size() < MAX_EMAILS) r.add(new Ui.Item(getString(R.string.add_email), null, "addemail"));
        r.add(new Ui.Item(getString(R.string.save), d.contactId == 0 ? formAccount : null, "save"));
        form.set(r, select);
        formHint();
    }

    Ui.Item value(String v, int name, String tag) {
        return v.isEmpty() ? new Ui.Item(getString(name), getString(R.string.empty), tag) : new Ui.Item(v, getString(name), tag);
    }

    Ui.Item fieldItem(Store.Field f, String type) {
        if (f.value.isEmpty()) return new Ui.Item(type, getString(R.string.empty), f);
        String sub = type;
        if (f.value.length() > 13) sub += " · " + f.value;
        return new Ui.Item(f.value, sub, f);
    }

    void formHint() {
        Ui.Item it = form.current();
        form.hint = getString(it != null && it.tag instanceof Store.Field ? R.string.hint_form_field : R.string.hint_form);
        form.nudgeHint();
    }

    void chooseInForm() {
        Ui.Item it = form.current();
        if (it == null) return;
        Object t = it.tag;
        if ("given".equals(t) || "family".equals(t) || t instanceof Store.Field) { editField(t, false); return; }
        if ("addphone".equals(t) || "addemail".equals(t)) {
            Store.Field f = new Store.Field();
            boolean phone = "addphone".equals(t);
            f.type = f.origType = phone ? Phone.TYPE_MOBILE : Email.TYPE_HOME;
            (phone ? draft.phones : draft.emails).add(f);
            editField(f, true);
            return;
        }
        if ("save".equals(t)) save();
    }

    /** # on a number or email: next type (Mobile → Home → Work → Main → Other). */
    void cycleType() {
        Ui.Item it = form.current();
        if (it == null || !(it.tag instanceof Store.Field)) return;
        Store.Field f = (Store.Field) it.tag;
        int[] types = draft.phones.contains(f) ? PHONE_TYPES : EMAIL_TYPES;
        int next = types[0];
        for (int i = 0; i < types.length; i++) if (types[i] == f.type) { next = types[(i + 1) % types.length]; break; }
        f.type = next;
        f.label = null;
        draft.dirty = true;
        refreshForm(form.selected());
    }

    void editField(Object what, boolean isNew) {
        editing = what;
        editingNew = isNew;
        String v;
        if ("given".equals(what) || "family".equals(what)) {
            boolean given = "given".equals(what);
            label.setText(getString(given ? R.string.first_name : R.string.last_name));
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
            v = given ? draft.given : draft.family;
        } else {
            Store.Field f = (Store.Field) what;
            boolean phone = draft.phones.contains(f);
            label.setText(phone ? getString(R.string.number) + " · " + phoneType(f.type, f.label)
                                : getString(R.string.email) + " · " + emailType(f.type, f.label));
            field.setInputType(phone ? InputType.TYPE_CLASS_PHONE
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
            v = f.value;
        }
        field.setHint("");
        field.setText(v);
        field.setSelection(field.getText().length());
        show(FIELD);
    }

    /** Punkt in the text field (by key or editor action; a double delivery counts once). */
    void confirmField() {
        long now = SystemClock.uptimeMillis();
        if (now - lastConfirm < 400) return;
        lastConfirm = now;
        String v = field.getText().toString().trim();
        int sel = form.selected();
        if ("given".equals(editing)) { if (!v.equals(draft.given)) draft.dirty = true; draft.given = v; }
        else if ("family".equals(editing)) { if (!v.equals(draft.family)) draft.dirty = true; draft.family = v; }
        else {
            Store.Field f = (Store.Field) editing;
            if (!v.equals(f.value)) draft.dirty = true;
            f.value = v;
            // an empty new field is simply dropped; an emptied existing one stays (empty) and is deleted on Save
            if (v.isEmpty() && f.dataId == 0) { draft.phones.remove(f); draft.emails.remove(f); }
        }
        refreshForm(sel);
        show(FORM);
    }

    void cancelField() {
        if (editingNew && editing instanceof Store.Field) {
            draft.phones.remove(editing);
            draft.emails.remove(editing);
        }
        refreshForm(form.selected());
        show(FORM);
    }

    void leaveForm() {
        if (draft.dirty && SystemClock.uptimeMillis() - discardArmed > 4000) {
            discardArmed = SystemClock.uptimeMillis();
            form.status(getString(R.string.unsaved));
            return;
        }
        Store.Draft d = draft;
        draft = null;
        if (oneShot && d.contactId == 0) { setResult(RESULT_CANCELED); finish(); return; }
        if (d.contactId != 0 && purpose != P_ADD_TO && card != null) { show(DETAIL); return; }
        show(LIST);
    }

    void save() {
        final Store.Draft d = draft;
        boolean any = !d.given.trim().isEmpty() || !d.family.trim().isEmpty();
        for (Store.Field f : d.phones) if (!f.value.trim().isEmpty()) any = true;
        for (Store.Field f : d.emails) if (!f.value.trim().isEmpty()) any = true;
        if (!any) { form.status(getString(R.string.need_something)); return; }
        form.status(getString(R.string.loading));
        bg(() -> {
            Store.Saved s = null;
            String err = null;
            long id = 0;
            try {
                s = Store.save(getContentResolver(), d);
                id = Store.resolve(getContentResolver(), s.lookup);
            } catch (Exception e) { err = e.getMessage() == null ? e.toString() : e.getMessage(); }
            final Store.Saved sv = s;
            final String er = err;
            final long cid = id;
            runOnUiThread(() -> {
                if (er != null) { form.status(getString(R.string.failed, er)); return; }
                draft = null;
                if (oneShot || purpose == P_ADD_TO) { done(sv.lookup); return; }
                load();
                if (cid > 0) openCard(cid, -1); else show(LIST);
                Ui.Rows v = cid > 0 ? detail : list;
                v.status(getString(sv.created && sv.accountType == null ? R.string.saved_local : R.string.saved));
            });
        });
    }

    // ------------------------------------------------------------------ labels

    String phoneType(int type, String label) {
        switch (type) {
            case Phone.TYPE_MOBILE: return getString(R.string.t_mobile);
            case Phone.TYPE_HOME: return getString(R.string.t_home);
            case Phone.TYPE_WORK: return getString(R.string.t_work);
            case Phone.TYPE_MAIN: return getString(R.string.t_main);
            case Phone.TYPE_OTHER: return getString(R.string.t_other);
            case Phone.TYPE_WORK_MOBILE: return getString(R.string.t_work_mobile);
            case Phone.TYPE_FAX_HOME: case Phone.TYPE_FAX_WORK: case Phone.TYPE_OTHER_FAX: return getString(R.string.t_fax);
            case Phone.TYPE_PAGER: return getString(R.string.t_pager);
            case Phone.TYPE_CUSTOM: return label != null && !label.isEmpty() ? label : getString(R.string.t_other);
            default: return Phone.getTypeLabel(getResources(), type, label).toString();
        }
    }

    String emailType(int type, String label) {
        switch (type) {
            case Email.TYPE_HOME: return getString(R.string.t_home);
            case Email.TYPE_WORK: return getString(R.string.t_work);
            case Email.TYPE_OTHER: return getString(R.string.t_other);
            case Email.TYPE_MOBILE: return getString(R.string.t_mobile);
            case Email.TYPE_CUSTOM: return label != null && !label.isEmpty() ? label : getString(R.string.email);
            default: return getString(R.string.email);
        }
    }

    String eventType(int type, String label) {
        switch (type) {
            case Event.TYPE_BIRTHDAY: return getString(R.string.birthday);
            case Event.TYPE_ANNIVERSARY: return getString(R.string.anniversary);
            case Event.TYPE_CUSTOM: return label != null && !label.isEmpty() ? label : getString(R.string.date);
            default: return getString(R.string.date);
        }
    }

    static final String[] MONTHS = {"January", "February", "March", "April", "May", "June", "July", "August",
        "September", "October", "November", "December"};
    static final Pattern DATE = Pattern.compile("^(\\d{4}|-)-?(\\d{2})-?(\\d{2})");

    /** "1980-05-12" -> "12 May 1980", "--05-12" (no year) -> "12 May"; anything else as is. */
    static String date(String s) {
        Matcher m = DATE.matcher(s.trim());
        if (!m.find()) return s;
        int month = Integer.parseInt(m.group(2)), day = Integer.parseInt(m.group(3));
        if (month < 1 || month > 12) return s;
        String y = m.group(1).length() == 4 ? " " + m.group(1) : "";
        return day + " " + MONTHS[month - 1] + y;
    }

    // ------------------------------------------------------------------ keys

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (screen == FIELD && e.getAction() == KeyEvent.ACTION_DOWN) {
            int c = e.getKeyCode();
            if (c == KeyEvent.KEYCODE_DPAD_CENTER || c == KeyEvent.KEYCODE_ENTER) { confirmField(); return true; }
            if (c == KeyEvent.KEYCODE_BACK && field.getText().length() == 0) { cancelField(); return true; }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public boolean onKeyDown(int c, KeyEvent e) {
        if (c == KeyEvent.KEYCODE_CALL && (screen == LIST || screen == DETAIL)) {
            if (purpose == P_NORMAL) call(callTarget());
            return true; // never let the system open the dialer on top
        }
        switch (screen) {
            case LIST:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: list.move(-1); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: list.move(1); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: chooseInList(); return true;
                    case KeyEvent.KEYCODE_STAR: if (!q.isEmpty()) search(""); return true;
                    case KeyEvent.KEYCODE_POUND:
                        if (purpose == P_NORMAL || purpose == P_ADD_TO) newContact();
                        return true;
                    case KeyEvent.KEYCODE_BACK:
                        if (!q.isEmpty()) { search(q.substring(0, q.length() - 1)); return true; }
                        setResult(RESULT_CANCELED);
                        finish();
                        return true;
                }
                if (c >= KeyEvent.KEYCODE_0 && c <= KeyEvent.KEYCODE_9) {
                    if (q.length() < 20) search(q + (char) ('0' + c - KeyEvent.KEYCODE_0));
                    return true;
                }
                break;
            case DETAIL:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: if (detail.move(-1)) { deleteArmed = 0; detailHint(); } return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: if (detail.move(1)) { deleteArmed = 0; detailHint(); } return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: chooseInDetail(); return true;
                    case KeyEvent.KEYCODE_POUND: {
                        Row r = row();
                        if (r == null || purpose == P_PICK_PHONE) return true;
                        if (r.kind.equals("phone")) text(r.e.value);
                        else if (r.kind.equals("delete")) {
                            if (deleteArmed > 0 && SystemClock.uptimeMillis() - deleteArmed < 6000) deleteNow();
                            else armDelete();
                        }
                        return true;
                    }
                    case KeyEvent.KEYCODE_BACK:
                        if (oneShot) { setResult(RESULT_CANCELED); finish(); return true; }
                        card = null;
                        show(LIST);
                        return true;
                }
                break;
            case FORM:
                switch (c) {
                    case KeyEvent.KEYCODE_DPAD_UP: if (form.move(-1)) formHint(); return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN: if (form.move(1)) formHint(); return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: chooseInForm(); return true;
                    case KeyEvent.KEYCODE_POUND: cycleType(); return true;
                    case KeyEvent.KEYCODE_BACK: leaveForm(); return true;
                }
                break;
        }
        return super.onKeyDown(c, e);
    }
}
