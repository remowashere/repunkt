package com.repunkt.phone;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The phone numbers of all contacts, read once into memory (a few hundred rows), with T9 search
 * and number → name lookup.
 */
final class Contacts {

    static final class Entry {
        final String name, number, label;
        final String t9Full;       // whole name as keypad digits, spaces dropped ("anna de vries" → 266233837)
        final String[] t9Words;    // each word of the name as keypad digits
        final String digits;       // number with only 0-9 (a leading +31 also kept as 0…)
        Entry(String name, String number, String label) {
            this.name = name; this.number = number; this.label = label;
            String plain = plain(name);
            String[] w = plain.split("[^a-z0-9]+");
            List<String> ws = new ArrayList<>();
            StringBuilder full = new StringBuilder();
            for (String s : w) if (!s.isEmpty()) { String t = t9(s); ws.add(t); full.append(t); }
            t9Words = ws.toArray(new String[0]);
            t9Full = full.toString();
            digits = digitsOf(number);
        }
    }

    final List<Entry> all = new ArrayList<>();
    private final Map<String, String> byTail = new HashMap<>(); // last 9 digits → name

    /** Read every phone number of every contact. Needs READ_CONTACTS; returns an empty list without it. */
    static Contacts load(Context c) {
        Contacts r = new Contacts();
        String[] cols = {Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL};
        try (Cursor k = c.getContentResolver().query(Phone.CONTENT_URI, cols, null, null, Phone.DISPLAY_NAME + " COLLATE NOCASE")) {
            while (k != null && k.moveToNext()) {
                String name = k.getString(0), number = k.getString(1);
                if (number == null || number.trim().isEmpty()) continue;
                if (name == null || name.isEmpty()) name = number;
                CharSequence label = Phone.getTypeLabel(c.getResources(), k.getInt(2), k.getString(3));
                Entry e = new Entry(name, number, label == null ? "" : label.toString());
                r.all.add(e);
                String t = tail(e.digits);
                if (t.length() >= 6 && !r.byTail.containsKey(t)) r.byTail.put(t, name);
            }
        } catch (Exception ignored) { } // no permission yet
        return r;
    }

    /** Contact name for a number, or null. Matches on the last 9 digits so 06…, +316… and 00316… agree. */
    String name(String number) {
        String t = tail(digitsOf(number));
        return t.length() >= 6 ? byTail.get(t) : null;
    }

    /** Name for a number straight from the contacts provider (for a single lookup, e.g. an incoming call). */
    static String lookup(Context c, String number) {
        if (number == null || number.isEmpty()) return null;
        Uri u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor k = c.getContentResolver().query(u, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (k != null && k.moveToFirst()) return k.getString(0);
        } catch (Exception ignored) { }
        return null;
    }

    /**
     * Contacts matching typed keypad digits: name matches (a word, or the name run together, starting with the
     * T9 digits) first, then numbers containing the digits. At most max results.
     */
    List<Entry> search(String typed, int max) {
        List<Entry> names = new ArrayList<>(), numbers = new ArrayList<>();
        String d = digitsOf(typed);
        if (d.isEmpty()) return names;
        for (Entry e : all) {
            boolean hit = e.t9Full.startsWith(d);
            for (String w : e.t9Words) if (w.startsWith(d)) hit = true;
            if (hit) names.add(e);
            else if (d.length() >= 3 && e.digits.contains(d)) numbers.add(e);
        }
        names.addAll(numbers);
        return names.size() > max ? new ArrayList<>(names.subList(0, max)) : names;
    }

    // ---------- helpers ----------

    /** Lower case, accents removed ("Zoë" → "zoe"). */
    static String plain(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    }

    /** Letters to keypad digits; digits stay, anything else is dropped. */
    static String t9(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (char ch : s.toCharArray()) {
            if (ch >= '0' && ch <= '9') { b.append(ch); continue; }
            int i = "abcdefghijklmnopqrstuvwxyz".indexOf(ch);
            if (i >= 0) b.append("22233344455566677778889999".charAt(i));
        }
        return b.toString();
    }

    /** Only the digits of a number; an international +31/0031 prefix becomes a national 0. */
    static String digitsOf(String number) {
        if (number == null) return "";
        String d = number.replaceAll("[^0-9+]", "");
        if (d.startsWith("+31")) d = "0" + d.substring(3);
        else if (d.startsWith("0031")) d = "0" + d.substring(4);
        return d.replace("+", "");
    }

    static String tail(String d) { return d.length() > 9 ? d.substring(d.length() - 9) : d; }
}
