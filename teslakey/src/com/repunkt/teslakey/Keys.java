package com.repunkt.teslakey;

import android.content.Context;
import java.io.File;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * The phone's Tesla key: a P-256 (secp256r1) key pair. It is created once and kept in the app's
 * private storage (Android 8.1 can't put ECDH keys in secure hardware), protected by the app
 * sandbox, the device PIN and full-disk encryption. The private key is only needed later for the
 * session handshake; pairing presents just the public key. The key can always be revoked in the car.
 */
final class Keys {
    private final File dir;
    private KeyPair pair;

    Keys(Context c) { dir = c.getFilesDir(); }

    /** Loads the stored key pair, or creates and stores one on first run. */
    KeyPair load() throws Exception {
        if (pair != null) return pair;
        File pk = new File(dir, "key.pkcs8"), pub = new File(dir, "key.x509");
        if (pk.exists() && pub.exists()) {
            KeyFactory kf = KeyFactory.getInstance("EC");
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(read(pk)));
            ECPublicKey p = (ECPublicKey) kf.generatePublic(new X509EncodedKeySpec(read(pub)));
            pair = new KeyPair(p, priv);
            return pair;
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        pair = g.generateKeyPair();
        write(pk, pair.getPrivate().getEncoded());
        write(pub, pair.getPublic().getEncoded());
        return pair;
    }

    /** The public key as Tesla wants it: uncompressed point 0x04 || X(32) || Y(32), 65 bytes. */
    byte[] publicKeyRaw() throws Exception {
        ECPoint w = ((ECPublicKey) load().getPublic()).getW();
        byte[] out = new byte[65];
        out[0] = 0x04;
        copy32(w.getAffineX(), out, 1);
        copy32(w.getAffineY(), out, 33);
        return out;
    }

    /** The key's short id the way Tesla derives it: first 4 bytes of SHA1(public key), hex. */
    String fingerprint() throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-1").digest(publicKeyRaw());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) sb.append(String.format("%02x", d[i]));
        return sb.toString();
    }

    private static void copy32(BigInteger v, byte[] out, int off) {
        byte[] b = v.toByteArray();            // big-endian, may have a leading 0x00 sign byte or be short
        int len = Math.min(b.length, 32);
        int src = b.length - len;
        for (int i = 0; i < 32; i++) out[off + i] = 0;
        System.arraycopy(b, src, out, off + 32 - len, len);
    }

    private static byte[] read(File f) throws Exception {
        byte[] b = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int n = 0;
            while (n < b.length) n += in.read(b, n, b.length - n);
        }
        return b;
    }

    private static void write(File f, byte[] b) throws Exception {
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) { o.write(b); }
        f.setReadable(false, false);
        f.setReadable(true, true);
    }
}
