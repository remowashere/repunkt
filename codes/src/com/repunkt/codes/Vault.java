package com.repunkt.codes;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The accounts, encrypted at rest.
 *
 * An AES-256-GCM key lives in the Android Keystore (it never leaves it; the app only asks it to
 * encrypt or decrypt). The account list is JSON, encrypted with that key and written to app-private
 * no-backup storage as  [1 byte version][12 byte IV][ciphertext + 16 byte tag].
 * Writes go to a temporary file first and are then renamed, so a crash never leaves half a file.
 */
final class Vault {
    static final String ALIAS = "com.repunkt.codes.vault";
    static final String FILE = "accounts.bin";
    static final int VERSION = 1;

    final File file;

    Vault(Context c) { file = new File(c.getNoBackupFilesDir(), FILE); }

    /** The keystore key, created on first use. */
    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return g.generateKey();
    }

    /** Read and decrypt. An absent file is an empty list; anything else that fails throws. */
    List<Otp.Account> load() throws Exception {
        List<Otp.Account> out = new ArrayList<>();
        if (!file.exists()) return out;
        byte[] all = read(file);
        if (all.length < 1 + 12 + 16 || all[0] != VERSION) throw new IllegalStateException("unknown vault format");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Arrays.copyOfRange(all, 1, 13)));
        byte[] plain = c.doFinal(all, 13, all.length - 13);
        try {
            JSONArray arr = new JSONObject(new String(plain, StandardCharsets.UTF_8)).getJSONArray("accounts");
            for (int i = 0; i < arr.length(); i++) out.add(fromJson(arr.getJSONObject(i)));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        return out;
    }

    /** Encrypt and write the whole list. */
    void save(List<Otp.Account> list) throws Exception {
        JSONArray arr = new JSONArray();
        for (Otp.Account a : list) arr.put(toJson(a));
        byte[] plain = new JSONObject().put("v", 1).put("accounts", arr).toString().getBytes(StandardCharsets.UTF_8);
        byte[] ct;
        byte[] iv;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());   // the keystore picks a fresh random IV
            iv = c.getIV();
            ct = c.doFinal(plain);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
        if (iv == null || iv.length != 12) throw new IllegalStateException("unexpected IV");
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(VERSION);
            o.write(iv);
            o.write(ct);
            o.getFD().sync();
        }
        if (!tmp.renameTo(file)) { tmp.delete(); throw new IllegalStateException("could not write vault"); }
    }

    static JSONObject toJson(Otp.Account a) throws Exception {
        return new JSONObject()
            .put("issuer", a.issuer).put("name", a.name).put("label", a.label)
            .put("secret", Otp.base32(a.secret))
            .put("algo", a.algo).put("digits", a.digits).put("period", a.period)
            .put("hotp", a.hotp).put("counter", a.counter);
    }

    static Otp.Account fromJson(JSONObject o) {
        Otp.Account a = new Otp.Account();
        a.issuer = o.optString("issuer");
        a.name = o.optString("name");
        a.label = o.optString("label");
        a.secret = Otp.base32(o.optString("secret"));
        a.algo = o.optString("algo", "SHA1");
        a.digits = o.optInt("digits", 6);
        a.period = o.optInt("period", 30);
        a.hotp = o.optBoolean("hotp");
        a.counter = o.optLong("counter");
        return a;
    }

    /** Same account already stored? Same secret and same kind (TOTP/HOTP) counts as the same. */
    static boolean contains(List<Otp.Account> list, Otp.Account x) {
        for (Otp.Account a : list) if (a.hotp == x.hotp && Arrays.equals(a.secret, x.secret)) return true;
        return false;
    }

    static void sort(List<Otp.Account> list) {
        Collections.sort(list, (a, b) -> a.title().compareToIgnoreCase(b.title()));
    }

    static byte[] read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return out.toByteArray();
        }
    }
}
