package com.repunkt.codes;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * One-time codes: HOTP (RFC 4226), TOTP (RFC 6238), Base32 (RFC 4648), otpauth:// URIs and
 * Google Authenticator export links (otpauth-migration://offline?data=…, a protobuf read by hand).
 *
 * Plain Java with no Android classes, so the self-test in codes/test/ can run it on a computer.
 */
final class Otp {

    private Otp() { }

    /** One account. The secret is raw key bytes; never logged or shown. */
    static final class Account {
        String issuer = "", name = "", label = "";   // label: the user's own name for it ("" = none)
        byte[] secret;
        String algo = "SHA1";                         // SHA1, SHA256 or SHA512
        int digits = 6, period = 30;
        boolean hotp;
        long counter;

        /** What the list shows: the user's label, else the issuer, else the account name. */
        String title() {
            if (!label.isEmpty()) return label;
            if (!issuer.isEmpty()) return issuer;
            return name.isEmpty() ? "?" : name;
        }

        /** Second line: issuer and account name, whatever of them is known. */
        String detail() {
            if (issuer.isEmpty() || name.isEmpty()) return issuer + name;
            return issuer + " · " + name;
        }

        /** The code to use now (TOTP) or at the current counter (HOTP). */
        String code(long unixMillis) {
            long c = hotp ? counter : Math.floorDiv(unixMillis / 1000, period);
            return hotp(secret, c, digits, algo);
        }

        /** Seconds until the TOTP code changes. */
        int remaining(long unixMillis) {
            long s = unixMillis / 1000;
            return (int) (period - Math.floorMod(s, period));
        }
    }

    // ---------- HOTP / TOTP ----------

    private static final int[] POW10 = {1, 10, 100, 1000, 10000, 100000, 1000000, 10000000, 100000000};

    /** RFC 4226 HOTP: HMAC over the 8-byte big-endian counter, dynamic truncation, last `digits` digits. */
    static String hotp(byte[] key, long counter, int digits, String algo) {
        try {
            Mac mac = Mac.getInstance("Hmac" + algo);
            mac.init(new SecretKeySpec(key.length == 0 ? new byte[1] : key, "RAW"));
            byte[] msg = new byte[8];
            for (int i = 7; i >= 0; i--) { msg[i] = (byte) counter; counter >>>= 8; }
            byte[] h = mac.doFinal(msg);
            int o = h[h.length - 1] & 0x0f;
            int bin = ((h[o] & 0x7f) << 24) | ((h[o + 1] & 0xff) << 16) | ((h[o + 2] & 0xff) << 8) | (h[o + 3] & 0xff);
            String s = Integer.toString(bin % POW10[digits]);
            StringBuilder b = new StringBuilder();
            for (int i = s.length(); i < digits; i++) b.append('0');
            return b.append(s).toString();
        } catch (Exception e) {
            throw new IllegalStateException("HMAC unavailable: " + algo);
        }
    }

    /** RFC 6238 TOTP at a given unix time in seconds. */
    static String totp(byte[] key, long unixSeconds, int period, int digits, String algo) {
        return hotp(key, Math.floorDiv(unixSeconds, period), digits, algo);
    }

    /** "123456" → "123 456", "12345678" → "1234 5678". */
    static String group(String code) {
        int h = code.length() / 2;
        return code.length() < 6 ? code : code.substring(0, h) + " " + code.substring(h);
    }

    // ---------- Base32 ----------

    private static final String B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    /** Base32 to bytes; spaces, dashes, padding and case are ignored. Null if not valid Base32. */
    static byte[] base32(String s) {
        if (s == null) return null;
        String t = s.replaceAll("[\\s\\-=]", "").toUpperCase(Locale.ROOT);
        if (t.isEmpty()) return null;
        // a valid unpadded length leaves 0, 2, 4, 5 or 7 characters over in the last 8-char group
        int rest = t.length() % 8;
        if (rest == 1 || rest == 3 || rest == 6) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buf = 0, bits = 0;
        for (int i = 0; i < t.length(); i++) {
            int v = B32.indexOf(t.charAt(i));
            if (v < 0) return null;
            buf = (buf << 5) | v;
            bits += 5;
            if (bits >= 8) { out.write((buf >> (bits - 8)) & 0xff); bits -= 8; }
        }
        return out.toByteArray();
    }

    /** Bytes to unpadded Base32. */
    static String base32(byte[] b) {
        StringBuilder s = new StringBuilder();
        int buf = 0, bits = 0;
        for (byte x : b) {
            buf = (buf << 8) | (x & 0xff);
            bits += 8;
            while (bits >= 5) { s.append(B32.charAt((buf >> (bits - 5)) & 31)); bits -= 5; }
        }
        if (bits > 0) s.append(B32.charAt((buf << (5 - bits)) & 31));
        return s.toString();
    }

    // ---------- otpauth:// ----------

    /** Parse one otpauth://totp/… or otpauth://hotp/… URI. Throws IllegalArgumentException with a short reason. */
    static Account parseUri(String uri) {
        String u = uri.trim();
        String lower = u.toLowerCase(Locale.ROOT);
        Account a = new Account();
        if (lower.startsWith("otpauth://totp/")) a.hotp = false;
        else if (lower.startsWith("otpauth://hotp/")) a.hotp = true;
        else throw new IllegalArgumentException("not an otpauth URI");
        String rest = u.substring("otpauth://totp/".length());
        int q = rest.indexOf('?');
        String label = decode(q < 0 ? rest : rest.substring(0, q), false);
        String query = q < 0 ? "" : rest.substring(q + 1);
        String secret = null, issuer = null;
        boolean haveCounter = false;
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String k = part.substring(0, eq).toLowerCase(Locale.ROOT), v = decode(part.substring(eq + 1), true);
            switch (k) {
                case "secret": secret = v; break;
                case "issuer": issuer = v.trim(); break;
                case "algorithm": a.algo = algo(v); break;
                case "digits": a.digits = number(v, 6, 8, "digits"); break;
                case "period": a.period = number(v, 1, 3600, "period"); break;
                case "counter": a.counter = Long.parseLong(v.trim()); haveCounter = true; break;
            }
        }
        a.secret = base32(secret);
        if (a.secret == null || a.secret.length == 0) throw new IllegalArgumentException("bad secret");
        if (a.hotp && !haveCounter) a.counter = 0;
        // label is "Issuer:account" or just "account"
        int colon = label.indexOf(':');
        String fromLabel = colon < 0 ? "" : label.substring(0, colon).trim();
        a.name = (colon < 0 ? label : label.substring(colon + 1)).trim();
        a.issuer = issuer != null && !issuer.isEmpty() ? issuer : fromLabel;
        return a;
    }

    static String algo(String v) {
        String a = v.trim().toUpperCase(Locale.ROOT).replace("-", "");
        if (a.equals("SHA1") || a.equals("SHA256") || a.equals("SHA512")) return a;
        throw new IllegalArgumentException("unsupported algorithm");
    }

    private static int number(String v, int min, int max, String what) {
        int n;
        try { n = Integer.parseInt(v.trim()); } catch (NumberFormatException e) { throw new IllegalArgumentException("bad " + what); }
        if (n < min || n > max) throw new IllegalArgumentException("bad " + what);
        return n;
    }

    /** Percent-decode as UTF-8; '+' is a space only in query values. */
    static String decode(String s, boolean plusIsSpace) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length() && hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0) {
                out.write(hex(s.charAt(i + 1)) * 16 + hex(s.charAt(i + 2)));
                i += 2;
            } else if (c == '+' && plusIsSpace) {
                out.write(' ');
            } else {
                byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(b, 0, b.length);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    // ---------- Google Authenticator export ----------

    /**
     * Parse otpauth-migration://offline?data=… . The data is base64 of a protobuf MigrationPayload:
     *   1 repeated OtpParameters { 1 bytes secret, 2 string name, 3 string issuer,
     *                              4 enum algorithm (1 SHA1, 2 SHA256, 3 SHA512, 4 MD5),
     *                              5 enum digits (1 six, 2 eight), 6 enum type (1 HOTP, 2 TOTP),
     *                              7 int64 counter }
     *   2..5 version / batch fields (ignored).
     * Accounts using MD5 or an unknown type are skipped (counted by the caller as unreadable).
     */
    static List<Account> parseMigration(String uri, int[] skipped) {
        String u = uri.trim();
        if (!u.toLowerCase(Locale.ROOT).startsWith("otpauth-migration://")) throw new IllegalArgumentException("not a migration URI");
        int q = u.indexOf('?');
        String data = null;
        if (q >= 0) for (String part : u.substring(q + 1).split("&")) {
            if (part.startsWith("data=")) data = decode(part.substring(5), false);
        }
        if (data == null) throw new IllegalArgumentException("no data");
        // '+' may have arrived as a space; accept URL-safe base64 too
        data = data.replace(' ', '+').replace('-', '+').replace('_', '/').replaceAll("\\s", "");
        while (data.length() % 4 != 0) data += "=";
        byte[] pb;
        try { pb = Base64.getDecoder().decode(data); } catch (IllegalArgumentException e) { throw new IllegalArgumentException("bad data"); }

        List<Account> out = new ArrayList<>();
        Pb r = new Pb(pb, 0, pb.length);
        while (r.more()) {
            int tag = r.varintInt();
            if (tag >>> 3 == 1 && (tag & 7) == 2) {
                Pb m = r.sub();
                Account a = otpParameters(m);
                if (a == null) skipped[0]++;
                else out.add(a);
            } else r.skip(tag & 7);
        }
        return out;
    }

    private static Account otpParameters(Pb m) {
        Account a = new Account();
        int algo = 1, digits = 1, type = 2;
        while (m.more()) {
            int tag = m.varintInt();
            int f = tag >>> 3, w = tag & 7;
            if (f == 1 && w == 2) a.secret = m.bytes();
            else if (f == 2 && w == 2) a.name = new String(m.bytes(), StandardCharsets.UTF_8).trim();
            else if (f == 3 && w == 2) a.issuer = new String(m.bytes(), StandardCharsets.UTF_8).trim();
            else if (f == 4 && w == 0) algo = m.varintInt();
            else if (f == 5 && w == 0) digits = m.varintInt();
            else if (f == 6 && w == 0) type = m.varintInt();
            else if (f == 7 && w == 0) a.counter = m.varint();
            else m.skip(w);
        }
        if (a.secret == null || a.secret.length == 0) return null;
        switch (algo) { case 0: case 1: a.algo = "SHA1"; break; case 2: a.algo = "SHA256"; break; case 3: a.algo = "SHA512"; break; default: return null; }
        a.digits = digits == 2 ? 8 : 6;
        if (type == 1) a.hotp = true; else if (type == 2 || type == 0) a.hotp = false; else return null;
        // Google puts "Issuer:account" in name when the issuer field was empty
        int colon = a.name.indexOf(':');
        if (colon >= 0) {
            String pre = a.name.substring(0, colon).trim();
            if (a.issuer.isEmpty()) a.issuer = pre;
            if (pre.equals(a.issuer)) a.name = a.name.substring(colon + 1).trim();
        }
        return a;
    }

    /** Minimal protobuf reader over a byte range. */
    private static final class Pb {
        final byte[] b; int p; final int end;
        Pb(byte[] b, int p, int end) { this.b = b; this.p = p; this.end = end; }
        boolean more() { return p < end; }
        long varint() {
            long v = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (p >= end) throw new IllegalArgumentException("truncated");
                int x = b[p++] & 0xff;
                v |= (long) (x & 0x7f) << shift;
                if ((x & 0x80) == 0) return v;
            }
            throw new IllegalArgumentException("bad varint");
        }
        int varintInt() { return (int) varint(); }
        int len() {
            long n = varint();
            if (n < 0 || n > end - p) throw new IllegalArgumentException("truncated");
            return (int) n;
        }
        byte[] bytes() { int n = len(); byte[] r = Arrays.copyOfRange(b, p, p + n); p += n; return r; }
        Pb sub() { int n = len(); Pb s = new Pb(b, p, p + n); p += n; return s; }
        void skip(int wire) {
            switch (wire) {
                case 0: varint(); break;
                case 1: p += 8; break;
                case 2: p += len(); break;
                case 5: p += 4; break;
                default: throw new IllegalArgumentException("bad wire type");
            }
            if (p > end) throw new IllegalArgumentException("truncated");
        }
    }

    // ---------- self-test ----------

    /** RFC 6238 appendix B and RFC 4226 appendix D test vectors. True if every code matches. */
    static boolean selfTest() {
        byte[] k1 = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        byte[] k256 = "12345678901234567890123456789012".getBytes(StandardCharsets.US_ASCII);
        byte[] k512 = "1234567890123456789012345678901234567890123456789012345678901234".getBytes(StandardCharsets.US_ASCII);
        long[] t = {59L, 1111111109L, 1111111111L, 1234567890L, 2000000000L, 20000000000L};
        String[] s1 = {"94287082", "07081804", "14050471", "89005924", "69279037", "65353130"};
        String[] s256 = {"46119246", "68084774", "67062674", "91819424", "90698825", "77737706"};
        String[] s512 = {"90693936", "25091201", "99943326", "93441116", "38618901", "47863826"};
        for (int i = 0; i < t.length; i++) {
            if (!totp(k1, t[i], 30, 8, "SHA1").equals(s1[i])) return false;
            if (!totp(k256, t[i], 30, 8, "SHA256").equals(s256[i])) return false;
            if (!totp(k512, t[i], 30, 8, "SHA512").equals(s512[i])) return false;
        }
        String[] h = {"755224", "287082", "359152", "969429", "338314", "254676", "287922", "162583", "399871", "520489"};
        for (int c = 0; c < h.length; c++) if (!hotp(k1, c, 6, "SHA1").equals(h[c])) return false;
        // Base32 round trip of the RFC key
        return Arrays.equals(base32(base32(k1)), k1) && base32("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ").length == 20;
    }
}
