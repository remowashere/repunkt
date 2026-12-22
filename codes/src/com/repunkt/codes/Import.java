package com.repunkt.codes;

import android.os.Environment;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Import from Download/codes.txt: one otpauth://totp/…, otpauth://hotp/… or
 * otpauth-migration://offline?data=… link per line. Empty lines and lines starting with # are ignored.
 * After reading, the file is overwritten with random bytes and deleted.
 */
final class Import {
    static final String NAME = "codes.txt";
    static final long MAX_SIZE = 256 * 1024;

    /** What was found in the file. */
    static final class Result {
        final List<Otp.Account> accounts = new ArrayList<>();
        int unreadable;
    }

    static File file() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), NAME);
    }

    /** Parse the file. Throws if it cannot be read at all. */
    static Result read(File f) throws Exception {
        if (f.length() > MAX_SIZE) throw new IllegalStateException("file too large");
        byte[] raw = Vault.read(f);
        String text = new String(raw, StandardCharsets.UTF_8);
        Arrays.fill(raw, (byte) 0);
        Result r = new Result();
        for (String line : text.split("\\r?\\n")) {
            String l = line.trim();
            if (l.startsWith("\uFEFF")) l = l.substring(1).trim();   // byte-order mark
            if (l.isEmpty() || l.startsWith("#")) continue;
            try {
                if (l.toLowerCase(java.util.Locale.ROOT).startsWith("otpauth-migration:")) {
                    int[] skipped = {0};
                    r.accounts.addAll(Otp.parseMigration(l, skipped));
                    r.unreadable += skipped[0];
                } else {
                    r.accounts.add(Otp.parseUri(l));
                }
            } catch (RuntimeException e) {
                r.unreadable++;    // never echo the line: it may hold a secret
            }
        }
        return r;
    }

    /**
     * Overwrite the file with random bytes, flush to disk, then delete it.
     * On flash storage the old blocks may survive in the controller; this is best effort.
     */
    static boolean wipe(File f) {
        try (RandomAccessFile w = new RandomAccessFile(f, "rws")) {
            long n = w.length();
            byte[] junk = new byte[4096];
            SecureRandom rnd = new SecureRandom();
            w.seek(0);
            for (long done = 0; done < n; done += junk.length) {
                rnd.nextBytes(junk);
                w.write(junk, 0, (int) Math.min(junk.length, n - done));
            }
            w.getFD().sync();
        } catch (Exception ignored) { }
        return f.delete() || !f.exists();
    }
}
