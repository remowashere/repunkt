package com.repunkt.contacts;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

/**
 * Keypad search: names turned into the digits you would press for them (2 = abc … 9 = wxyz), and a
 * typed digit string matched against the starts of words. "26" finds "Anna" and "86" finds "Vos"; typing on
 * past the end of a word carries into the next one ("26623" = "Anna d…"); 0 splits the search into
 * parts that must each start a later word ("2660867" = "Anna … Vos").
 */
final class T9 {
    private T9() { }

    //                                   a  b  c  d  e  f  g  h  i  j  k  l  m  n  o  p  q  r  s  t  u  v  w  x  y  z
    private static final char[] KEY = "22233344455566677778889999".toCharArray();

    /** The keypad digits of each word in name ("Anna de Vos" -> ["2662", "33", "867"]). */
    static String[] words(String name) {
        List<String> out = new ArrayList<>();
        if (name == null) return new String[0];
        // é -> e, ü -> u: drop the accents, then map letters; digits stay digits; anything else splits words
        String s = Normalizer.normalize(name.toLowerCase(), Normalizer.Form.NFD).replaceAll("\\p{M}", "")
            .replace("ß", "ss").replace("ø", "o").replace("æ", "ae").replace("ł", "l");
        StringBuilder w = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') w.append(KEY[c - 'a']);
            else if (c >= '0' && c <= '9') w.append(c);
            else if (c == '\'') continue;             // "O'Brien" is one word
            else if (w.length() > 0) { out.add(w.toString()); w.setLength(0); }
        }
        if (w.length() > 0) out.add(w.toString());
        return out.toArray(new String[0]);
    }

    /** Does the typed digit string q match the start of a word (or run of words) in w? */
    static boolean name(String[] w, String q) {
        if (q.isEmpty()) return true;
        if (q.indexOf('0') >= 0) {
            // parts separated by 0: each part starts a word, in order
            String[] parts = q.split("0+");
            int from = 0;
            for (String part : parts) {
                if (part.isEmpty()) continue;
                int hit = -1;
                for (int i = from; i < w.length; i++) if (run(w, i, part)) { hit = i; break; }
                if (hit < 0) return false;
                from = hit + 1;
            }
            return true;
        }
        for (int i = 0; i < w.length; i++) if (run(w, i, q)) return true;
        return false;
    }

    /** Words from i on, glued together, start with q. */
    private static boolean run(String[] w, int i, String q) {
        int at = 0;
        for (int j = i; j < w.length && at < q.length(); j++) {
            String x = w[j];
            int n = Math.min(x.length(), q.length() - at);
            if (!x.regionMatches(0, q, at, n)) return false;
            at += n;
            if (n < x.length()) break; // q ended inside this word
        }
        return at == q.length();
    }

    /** Just the digits of a phone number, plus a national form ("0…") for numbers written "+cc…". */
    static String phone(String number) {
        if (number == null) return "";
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < number.length(); i++) {
            char c = number.charAt(i);
            if (c >= '0' && c <= '9') d.append(c);
        }
        String digits = d.toString();
        if (!number.trim().startsWith("+") && !digits.startsWith("00")) return digits;
        // +31 6 … is dialled at home as 06 …; the country code is 1–3 digits, so keep all three guesses
        String intl = digits.startsWith("00") ? digits.substring(2) : digits;
        StringBuilder all = new StringBuilder(digits);
        for (int cc = 1; cc <= 3 && cc < intl.length(); cc++) all.append('|').append('0').append(intl.substring(cc));
        return all.toString();
    }
}
