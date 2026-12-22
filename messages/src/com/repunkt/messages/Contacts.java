package com.repunkt.messages;

import android.content.Context;
import android.database.Cursor;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Phone numbers from the address book, and keypad (T9) search over names and numbers. */
final class Contacts {
    private Contacts() { }

    static final class Entry {
        String name, number, label;
        String[] words;  // T9 digits of each word of the name
        String all;      // T9 digits of the whole name without spaces
        String digits;   // the number, digits only
        int score;
    }

    static List<Entry> load(Context c) {
        List<Entry> r = new ArrayList<>();
        String[] cols = {Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL};
        try (Cursor k = c.getContentResolver().query(Phone.CONTENT_URI, cols, null, null, Phone.DISPLAY_NAME + " COLLATE NOCASE")) {
            while (k != null && k.moveToNext()) {
                Entry e = new Entry();
                e.name = k.getString(0) == null ? "" : k.getString(0);
                e.number = k.getString(1);
                if (e.number == null) continue;
                e.label = Phone.getTypeLabel(c.getResources(), k.getInt(2), k.getString(3)).toString();
                String t = t9(e.name).trim();
                e.words = t.split(" +");
                e.all = t.replace(" ", "");
                e.digits = e.number.replaceAll("[^0-9]", "");
                r.add(e);
            }
        } catch (Exception ignored) { } // no permission
        return r;
    }

    /** Keypad digits for s: letters by the phone keypad, digits kept, everything else a space. */
    static String t9(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        StringBuilder b = new StringBuilder(n.length());
        for (char ch : n.toCharArray()) {
            if (ch >= '0' && ch <= '9') b.append(ch);
            else if (ch >= 'a' && ch <= 'z') b.append("22233344455566677778889999".charAt(ch - 'a'));
            else b.append(' ');
        }
        return b.toString();
    }

    /**
     * Entries matching the typed digits q: a word of the name starts with q (best), the name as a
     * whole starts with q, or the number contains q. Empty q lists everyone.
     */
    static List<Entry> match(List<Entry> all, String q, int max) {
        List<Entry> r = new ArrayList<>();
        String d = q.replaceAll("[^0-9]", "");
        for (Entry e : all) {
            int s = -1;
            if (d.isEmpty()) s = 3;
            else {
                for (String w : e.words) if (w.startsWith(d)) { s = 0; break; }
                if (s < 0 && e.all.startsWith(d)) s = 1;
                if (s < 0 && d.length() >= 2 && (e.digits.contains(d)
                        || (d.startsWith("0") && d.length() >= 4 && e.digits.contains(d.substring(1))))) s = 2;
            }
            if (s >= 0) { e.score = s; r.add(e); }
        }
        Collections.sort(r, (a, b) -> a.score != b.score ? a.score - b.score : a.name.compareToIgnoreCase(b.name));
        return r.size() > max ? new ArrayList<>(r.subList(0, max)) : r;
    }
}
