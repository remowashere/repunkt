package com.repunkt.codes;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * Plain-Java checks for Otp, run on a computer (not part of the APK): bash codes/test/run.sh
 * Covers the RFC 6238 / RFC 4226 vectors, Base32, otpauth:// parsing and a hand-built
 * Google Authenticator export payload.
 */
public class OtpTest {
    static int fails;

    static void check(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) fails++;
    }

    public static void main(String[] args) {
        check(Otp.selfTest(), "RFC 6238 + RFC 4226 vectors (Otp.selfTest)");

        // Base32 edge cases
        check(Otp.base32("JBSWY3DPEHPK3PXP") != null, "base32 plain");
        check(Otp.base32("jbsw y3dp ehpk 3pxp") != null, "base32 lower case with spaces");
        check(Otp.base32("JBSWY3DP1") == null, "base32 rejects 1");
        check(Otp.base32("A") == null, "base32 rejects bad length");
        check(Otp.base32("") == null, "base32 rejects empty");

        // otpauth URI, the Key Uri Format example
        Otp.Account a = Otp.parseUri("otpauth://totp/ACME%20Co:john.doe@email.com?secret=HXDMVJECJJWSRB3HWIZR4IFUGFTMXBOZ&issuer=ACME%20Co&algorithm=SHA1&digits=6&period=30");
        check(a.issuer.equals("ACME Co") && a.name.equals("john.doe@email.com") && !a.hotp && a.digits == 6, "otpauth totp label/issuer");
        Otp.Account s = Otp.parseUri("otpauth://totp/x?secret=" + Otp.base32("12345678901234567890".getBytes(StandardCharsets.US_ASCII)) + "&digits=8");
        check(s.code(59_000L).equals("94287082"), "otpauth secret → RFC code at t=59");
        Otp.Account h = Otp.parseUri("otpauth://hotp/Bank:me?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&counter=3");
        check(h.hotp && h.counter == 3 && h.code(0).equals("969429") && h.issuer.equals("Bank"), "otpauth hotp counter");
        check(Otp.parseUri("otpauth://totp/x?secret=GEZDGNBV&algorithm=sha256").algo.equals("SHA256"), "algorithm case-insensitive");
        boolean threw = false;
        try { Otp.parseUri("otpauth://totp/x?secret=NOT-BASE32-1"); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "bad secret rejected");
        check(Otp.group("123456").equals("123 456") && Otp.group("12345678").equals("1234 5678"), "grouping");

        // Google Authenticator export, built by hand
        byte[] key = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        field(payload, 1, params(key, "alice@example.com", "Example", 1, 1, 2, 0));
        field(payload, 1, params(key, "Other:bob", "", 2, 2, 1, 5));
        field(payload, 1, params(key, "md5", "Old", 4, 1, 2, 0)); // MD5: must be skipped
        varint(payload, (2 << 3)); varint(payload, 1); // version = 1
        String data = Base64.getEncoder().encodeToString(payload.toByteArray());
        String uri = "otpauth-migration://offline?data=" + data.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D");
        int[] skipped = {0};
        List<Otp.Account> list = Otp.parseMigration(uri, skipped);
        check(list.size() == 2 && skipped[0] == 1, "migration: 2 accounts, 1 skipped");
        check(list.get(0).issuer.equals("Example") && list.get(0).name.equals("alice@example.com") && list.get(0).code(59_000L).equals("287082"),
              "migration: TOTP SHA1 6 digits");
        check(list.get(1).hotp && list.get(1).counter == 5 && list.get(1).issuer.equals("Other") && list.get(1).name.equals("bob")
              && list.get(1).digits == 8 && list.get(1).algo.equals("SHA256"), "migration: HOTP SHA256 8 digits, issuer from name");

        System.out.println(fails == 0 ? "ALL OK" : fails + " FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }

    static byte[] params(byte[] secret, String name, String issuer, int algo, int digits, int type, long counter) {
        ByteArrayOutputStream m = new ByteArrayOutputStream();
        field(m, 1, secret);
        field(m, 2, name.getBytes(StandardCharsets.UTF_8));
        if (!issuer.isEmpty()) field(m, 3, issuer.getBytes(StandardCharsets.UTF_8));
        varint(m, 4 << 3); varint(m, algo);
        varint(m, 5 << 3); varint(m, digits);
        varint(m, 6 << 3); varint(m, type);
        if (counter != 0) { varint(m, 7 << 3); varint(m, counter); }
        return m.toByteArray();
    }

    static void field(ByteArrayOutputStream o, int f, byte[] b) {
        varint(o, (f << 3) | 2); varint(o, b.length); o.write(b, 0, b.length);
    }

    static void varint(ByteArrayOutputStream o, long v) {
        while ((v & ~0x7fL) != 0) { o.write((int) ((v & 0x7f) | 0x80)); v >>>= 7; }
        o.write((int) v);
    }
}
