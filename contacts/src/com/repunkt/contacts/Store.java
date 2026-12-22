package com.repunkt.contacts;

import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Note;
import android.provider.ContactsContract.CommonDataKinds.Organization;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal;
import android.provider.ContactsContract.Contacts;
import android.provider.ContactsContract.Data;
import android.provider.ContactsContract.PhoneLookup;
import android.provider.ContactsContract.RawContacts;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Everything that talks to the contacts provider: the light list, one contact's details, and saving.
 * All methods block; call them off the UI thread.
 *
 * Writes go through the normal (non sync-adapter) API, so the provider marks the rows dirty or
 * deleted and DAVx5 uploads the change to iCloud on its next sync.
 */
final class Store {
    private Store() { }

    /** One row of the list: just what is needed to show, search and call. */
    static final class Person {
        long id;
        String lookup, name, number;  // number = the default (or first) phone, may be null
        boolean starred;
        String[] t9;                  // keypad digits per word of the name
        String phones = "";           // digits of all numbers, '|'-separated, for number search
        int phoneCount;
    }

    /** One data row of a contact (a number, an email, an address …). */
    static final class Entry {
        long dataId, rawId;
        String value, extra;          // extra: e.g. job title, the second line
        int type;
        String label;
        boolean primary;
    }

    /** One contact with all its details. */
    static final class Card {
        long id, nameRaw;
        String lookup, name;
        boolean starred;
        final List<Long> raws = new ArrayList<>();
        Entry nameRow;                 // structured name of nameRaw (value = given, extra = family), may be null
        String prefix = "", middle = "", suffix = "";
        final List<Entry> phones = new ArrayList<>(), emails = new ArrayList<>(), addresses = new ArrayList<>(),
            events = new ArrayList<>(), notes = new ArrayList<>(), orgs = new ArrayList<>();
    }

    /** An editable field in the form: a number or an email. */
    static final class Field {
        long dataId;                  // 0 = new
        String value = "", orig = "";
        int type, origType;
        String label;
        boolean changed() { return !value.equals(orig) || type != origType; }
    }

    /** What the form edits; contactId 0 = a new contact. */
    static final class Draft {
        long contactId, rawId, nameDataId;
        String given = "", family = "", prefix = "", middle = "", suffix = "";
        String origGiven = "", origFamily = "";
        final List<Field> phones = new ArrayList<>(), emails = new ArrayList<>();
        boolean dirty;
    }

    /** Result of a save: the contact, and the account a new one went into (null type = phone only). */
    static final class Saved {
        Uri lookup;
        String accountType, accountName;
        boolean created;
    }

    // ------------------------------------------------------------------ list

    static List<Person> all(ContentResolver cr) {
        Map<Long, Person> byId = new HashMap<>();
        List<Person> out = new ArrayList<>();
        try (Cursor c = cr.query(Contacts.CONTENT_URI,
                new String[]{Contacts._ID, Contacts.LOOKUP_KEY, Contacts.DISPLAY_NAME_PRIMARY, Contacts.STARRED},
                null, null, null)) {
            while (c != null && c.moveToNext()) {
                Person p = new Person();
                p.id = c.getLong(0);
                p.lookup = c.getString(1);
                p.name = c.getString(2);
                if (p.name == null || p.name.trim().isEmpty()) p.name = "?";
                p.starred = c.getInt(3) != 0;
                p.t9 = T9.words(p.name);
                byId.put(p.id, p);
                out.add(p);
            }
        }
        // all numbers in one pass; the default one (super primary) wins, else the first seen
        Set<Long> hasDefault = new HashSet<>();
        Map<Long, StringBuilder> digits = new HashMap<>();
        try (Cursor c = cr.query(Phone.CONTENT_URI,
                new String[]{Phone.CONTACT_ID, Phone.NUMBER, Phone.IS_SUPER_PRIMARY}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                Person p = byId.get(c.getLong(0));
                String n = c.getString(1);
                if (p == null || n == null) continue;
                p.phoneCount++;
                boolean def = c.getInt(2) != 0;
                if (p.number == null || (def && !hasDefault.contains(p.id))) p.number = n;
                if (def) hasDefault.add(p.id);
                StringBuilder b = digits.get(p.id);
                if (b == null) digits.put(p.id, b = new StringBuilder());
                b.append('|').append(T9.phone(n));
            }
        }
        for (Map.Entry<Long, StringBuilder> e : digits.entrySet()) byId.get(e.getKey()).phones = e.getValue().toString();
        final Collator col = Collator.getInstance();
        col.setStrength(Collator.PRIMARY);
        Collections.sort(out, (a, b) -> a.starred != b.starred ? (a.starred ? -1 : 1) : col.compare(a.name, b.name));
        return out;
    }

    // ------------------------------------------------------------------ one contact

    static Card card(ContentResolver cr, long id) {
        Card k = new Card();
        k.id = id;
        try (Cursor c = cr.query(ContentUris.withAppendedId(Contacts.CONTENT_URI, id),
                new String[]{Contacts.LOOKUP_KEY, Contacts.DISPLAY_NAME_PRIMARY, Contacts.STARRED, Contacts.NAME_RAW_CONTACT_ID},
                null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            k.lookup = c.getString(0);
            k.name = c.getString(1);
            if (k.name == null) k.name = "?";
            k.starred = c.getInt(2) != 0;
            k.nameRaw = c.getLong(3);
        }
        try (Cursor c = cr.query(RawContacts.CONTENT_URI, new String[]{RawContacts._ID},
                RawContacts.CONTACT_ID + "=? AND " + RawContacts.DELETED + "=0", new String[]{"" + id}, RawContacts._ID)) {
            while (c != null && c.moveToNext()) k.raws.add(c.getLong(0));
        }
        if (k.raws.isEmpty()) return null;
        if (!k.raws.contains(k.nameRaw)) k.nameRaw = k.raws.get(0);

        Set<String> seenNumbers = new HashSet<>();
        try (Cursor c = cr.query(Data.CONTENT_URI,
                new String[]{Data._ID, Data.RAW_CONTACT_ID, Data.MIMETYPE, Data.DATA1, Data.DATA2, Data.DATA3,
                    Data.DATA4, Data.DATA5, Data.DATA6, Data.IS_SUPER_PRIMARY},
                Data.CONTACT_ID + "=?", new String[]{"" + id}, Data.RAW_CONTACT_ID + "," + Data._ID)) {
            while (c != null && c.moveToNext()) {
                String mime = c.getString(2);
                Entry e = new Entry();
                e.dataId = c.getLong(0);
                e.rawId = c.getLong(1);
                e.primary = c.getInt(9) != 0;
                if (!k.raws.contains(e.rawId)) continue; // rows of a raw contact that is being deleted
                if (StructuredName.CONTENT_ITEM_TYPE.equals(mime)) {
                    if (e.rawId != k.nameRaw || k.nameRow != null) continue;
                    e.value = nz(c.getString(4));  // given
                    e.extra = nz(c.getString(5));  // family
                    k.prefix = nz(c.getString(6));
                    k.middle = nz(c.getString(7));
                    k.suffix = nz(c.getString(8));
                    k.nameRow = e;
                    continue;
                }
                e.value = c.getString(3);
                if (e.value == null || e.value.trim().isEmpty()) continue;
                e.type = c.isNull(4) ? 0 : c.getInt(4);
                e.label = c.getString(5);
                if (Phone.CONTENT_ITEM_TYPE.equals(mime)) {
                    // the same number in two linked raw contacts shows (and is edited) once
                    if (!seenNumbers.add(T9.phone(e.value))) continue;
                    k.phones.add(e);
                }
                else if (Email.CONTENT_ITEM_TYPE.equals(mime)) k.emails.add(e);
                else if (StructuredPostal.CONTENT_ITEM_TYPE.equals(mime)) k.addresses.add(e);
                else if (Event.CONTENT_ITEM_TYPE.equals(mime)) k.events.add(e);
                else if (Note.CONTENT_ITEM_TYPE.equals(mime)) k.notes.add(e);
                else if (Organization.CONTENT_ITEM_TYPE.equals(mime)) {
                    e.extra = c.getString(6); // title (data4)
                    k.orgs.add(e);
                }
            }
        }
        // default number first
        for (int i = 0; i < k.phones.size(); i++) if (k.phones.get(i).primary) { k.phones.add(0, k.phones.remove(i)); break; }
        return k;
    }

    /** The contact id behind any contacts URI (lookup, contact id, raw contact), or 0. */
    static long resolve(ContentResolver cr, Uri u) {
        if (u == null) return 0;
        try {
            if (u.toString().contains("/raw_contacts/")) {
                Uri l = RawContacts.getContactLookupUri(cr, u);
                if (l != null) u = l;
            }
            Uri c = Contacts.lookupContact(cr, u);
            if (c != null) return ContentUris.parseId(c);
        } catch (Exception ignored) { }
        try { return Long.parseLong(u.getLastPathSegment()); } catch (Exception e) { return 0; }
    }

    static long byNumber(ContentResolver cr, String number) {
        if (number == null || number.trim().isEmpty()) return 0;
        try (Cursor c = cr.query(Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                new String[]{PhoneLookup._ID}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) { }
        return 0;
    }

    static long byEmail(ContentResolver cr, String email) {
        if (email == null || email.trim().isEmpty()) return 0;
        try (Cursor c = cr.query(Uri.withAppendedPath(Email.CONTENT_LOOKUP_URI, Uri.encode(email)),
                new String[]{Email.CONTACT_ID}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getLong(0);
        } catch (Exception ignored) { }
        return 0;
    }

    // ------------------------------------------------------------------ where new contacts go

    /**
     * The account new contacts are written to: the one holding the most raw contacts, leaving out
     * SIM and phone-local accounts. With DAVx5 that is the iCloud address book. null = none found.
     */
    static String[] account(ContentResolver cr) {
        Map<String, Integer> count = new HashMap<>();
        try (Cursor c = cr.query(RawContacts.CONTENT_URI, new String[]{RawContacts.ACCOUNT_TYPE, RawContacts.ACCOUNT_NAME},
                RawContacts.DELETED + "=0", null, null)) {
            while (c != null && c.moveToNext()) {
                String t = c.getString(0), n = c.getString(1);
                if (local(t) || n == null) continue;
                String key = t + "\n" + n;
                Integer was = count.get(key);
                count.put(key, was == null ? 1 : was + 1);
            }
        }
        String best = null;
        int most = -1;
        for (Map.Entry<String, Integer> e : count.entrySet()) {
            int n = e.getValue();
            boolean dav = e.getKey().contains("davdroid") || e.getKey().contains("davx5");
            boolean bestDav = best != null && (best.contains("davdroid") || best.contains("davx5"));
            if (n > most || (n == most && dav && !bestDav)) { best = e.getKey(); most = n; }
        }
        return best == null ? null : best.split("\n", 2);
    }

    /** SIM cards and "on this phone" accounts: not where a synced contact belongs. */
    static boolean local(String type) {
        if (type == null || type.trim().isEmpty()) return true;
        String t = type.toLowerCase(Locale.ROOT);
        return t.contains("sim") || t.contains("local") || t.endsWith(".phone") || t.contains("phone.account")
            || t.equals("com.android.contacts");
    }

    // ------------------------------------------------------------------ writing

    static Draft draft(Card k) {
        Draft d = new Draft();
        d.contactId = k.id;
        d.rawId = k.nameRaw;
        if (k.nameRow != null) {
            d.nameDataId = k.nameRow.dataId;
            d.given = d.origGiven = k.nameRow.value;
            d.family = d.origFamily = k.nameRow.extra;
            d.prefix = k.prefix; d.middle = k.middle; d.suffix = k.suffix;
        }
        for (Entry e : k.phones) d.phones.add(field(e));
        for (Entry e : k.emails) d.emails.add(field(e));
        return d;
    }

    private static Field field(Entry e) {
        Field f = new Field();
        f.dataId = e.dataId;
        f.value = f.orig = e.value;
        f.type = f.origType = e.type;
        f.label = e.label;
        return f;
    }

    static String joinName(Draft d) {
        StringBuilder b = new StringBuilder();
        for (String s : new String[]{d.prefix, d.given, d.middle, d.family, d.suffix}) {
            if (s == null || s.trim().isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(s.trim());
        }
        return b.toString();
    }

    /** Write the draft in one batch; a new contact goes into the synced address book. */
    static Saved save(ContentResolver cr, Draft d) throws Exception {
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        Saved s = new Saved();
        int back = -1; // index of the raw-contact insert to refer back to, for a new contact
        if (d.contactId == 0) {
            String[] acc = account(cr);
            s.created = true;
            if (acc != null) { s.accountType = acc[0]; s.accountName = acc[1]; }
            ops.add(ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.ACCOUNT_TYPE, s.accountType)
                .withValue(RawContacts.ACCOUNT_NAME, s.accountName)
                .build());
            back = 0;
        }

        // name
        String given = d.given.trim(), family = d.family.trim();
        boolean hasName = !given.isEmpty() || !family.isEmpty();
        if (d.nameDataId > 0) {
            Uri row = ContentUris.withAppendedId(Data.CONTENT_URI, d.nameDataId);
            if (!given.equals(d.origGiven) || !family.equals(d.origFamily)) {
                String full = joinName(d);
                if (full.isEmpty()) ops.add(ContentProviderOperation.newDelete(row).build());
                else ops.add(ContentProviderOperation.newUpdate(row)
                    .withValue(StructuredName.GIVEN_NAME, empty(given))
                    .withValue(StructuredName.FAMILY_NAME, empty(family))
                    .withValue(StructuredName.DISPLAY_NAME, full)
                    .build());
            }
        } else if (hasName) {
            ops.add(insert(d.rawId, back, StructuredName.CONTENT_ITEM_TYPE)
                .withValue(StructuredName.GIVEN_NAME, empty(given))
                .withValue(StructuredName.FAMILY_NAME, empty(family))
                .withValue(StructuredName.DISPLAY_NAME, joinName(d))
                .build());
        }

        rows(ops, d.phones, d.rawId, back, Phone.CONTENT_ITEM_TYPE, Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.TYPE_CUSTOM);
        rows(ops, d.emails, d.rawId, back, Email.CONTENT_ITEM_TYPE, Email.ADDRESS, Email.TYPE, Email.LABEL, Email.TYPE_CUSTOM);

        if (ops.isEmpty()) { // nothing changed
            s.lookup = Contacts.getLookupUri(cr, ContentUris.withAppendedId(Contacts.CONTENT_URI, d.contactId));
            return s;
        }
        ContentProviderResult[] r = cr.applyBatch(ContactsContract.AUTHORITY, ops);
        if (d.contactId == 0) s.lookup = RawContacts.getContactLookupUri(cr, r[0].uri);
        else {
            // the contact id can change if the provider re-aggregates; go via the raw contact
            Uri raw = ContentUris.withAppendedId(RawContacts.CONTENT_URI, d.rawId);
            s.lookup = RawContacts.getContactLookupUri(cr, raw);
        }
        return s;
    }

    /** Insert, update or delete the rows of one kind (numbers or emails). An emptied field is deleted. */
    private static void rows(List<ContentProviderOperation> ops, List<Field> fields, long raw, int back, String mime,
                             String valueCol, String typeCol, String labelCol, int custom) {
        for (Field f : fields) {
            String v = f.value.trim();
            if (f.dataId > 0) {
                Uri row = ContentUris.withAppendedId(Data.CONTENT_URI, f.dataId);
                if (v.isEmpty()) ops.add(ContentProviderOperation.newDelete(row).build());
                else if (!v.equals(f.orig) || f.type != f.origType) ops.add(ContentProviderOperation.newUpdate(row)
                    .withValue(valueCol, v)
                    .withValue(typeCol, f.type)
                    .withValue(labelCol, f.type == custom ? f.label : null)
                    .build());
            } else if (!v.isEmpty()) {
                ops.add(insert(raw, back, mime)
                    .withValue(valueCol, v)
                    .withValue(typeCol, f.type)
                    .withValue(labelCol, f.type == custom ? f.label : null)
                    .build());
            }
        }
    }

    private static ContentProviderOperation.Builder insert(long raw, int back, String mime) {
        ContentProviderOperation.Builder b = ContentProviderOperation.newInsert(Data.CONTENT_URI);
        if (back >= 0) b.withValueBackReference(Data.RAW_CONTACT_ID, back);
        else b.withValue(Data.RAW_CONTACT_ID, raw);
        return b.withValue(Data.MIMETYPE, mime);
    }

    /** Delete every raw contact of the contact; the provider flags them so DAVx5 removes them from iCloud. */
    static int delete(ContentResolver cr, Card k) {
        return cr.delete(RawContacts.CONTENT_URI, RawContacts.CONTACT_ID + "=?", new String[]{"" + k.id});
    }

    static void star(ContentResolver cr, long id, boolean on) {
        ContentValues v = new ContentValues();
        v.put(Contacts.STARRED, on ? 1 : 0);
        cr.update(ContentUris.withAppendedId(Contacts.CONTENT_URI, id), v, null, null);
    }

    static String nz(String s) { return s == null ? "" : s; }
    private static String empty(String s) { return s.isEmpty() ? null : s; }
}
