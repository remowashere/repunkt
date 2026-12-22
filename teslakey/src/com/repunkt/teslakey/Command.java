package com.repunkt.teslakey;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Builds an authenticated (AES-128-GCM) VCSEC command — lock or unlock — over an established
 * session. Follows Tesla's protocol.md "command signing":
 *
 *   command   = VCSEC.UnsignedMessage{ RKEAction = UNLOCK(0) | LOCK(1) }
 *   metadata  = TLV{ SIG_TYPE=AES_GCM_PERSONALIZED, DOMAIN, PERSONALIZATION=VIN, EPOCH,
 *                    EXPIRES_AT(4B BE), COUNTER(4B BE), FLAGS(if set) } + 0xFF
 *   ciphertext,tag = AES-128-GCM(K, nonce, command, AAD=SHA256(metadata))
 *   RoutableMessage{ to=domain, from=rand, protobuf_message_as_bytes=ciphertext,
 *                    signature_data{ signer_identity=our pubkey, AES_GCM_Personalized{epoch,nonce,counter,expires_at,tag} },
 *                    flags, uuid }
 */
final class Command {
    static final int RKE_UNLOCK = 0, RKE_LOCK = 1;
    static final int UM_RKE_ACTION = 2;                       // UnsignedMessage.RKEAction
    static final int SIGNATURE_TYPE_AES_GCM_PERSONALIZED = 5;
    static final int FLAG_ENCRYPT_RESPONSE = 1;               // bit position
    // metadata tags
    static final int TAG_SIGNATURE_TYPE = 0, TAG_DOMAIN = 1, TAG_PERSONALIZATION = 2,
        TAG_EPOCH = 3, TAG_EXPIRES_AT = 4, TAG_COUNTER = 5, TAG_FLAGS = 7;
    // SignatureData / KeyIdentity / AES_GCM_Personalized_Signature_Data field numbers
    static final int SD_SIGNER_IDENTITY = 1, SD_AES_GCM = 5, KI_PUBLIC_KEY = 1;
    static final int GCM_EPOCH = 1, GCM_NONCE = 2, GCM_COUNTER = 3, GCM_EXPIRES_AT = 4, GCM_TAG = 5;

    /** The VCSEC command body: UnsignedMessage{ RKEAction = action }. */
    static byte[] rke(int action) { return new Proto().uint(UM_RKE_ACTION, action).toBytes(); }

    /**
     * @param ourPub   our 65-byte public key (signer identity)
     * @param k        the session AES key
     * @param vin      personalization
     * @param domain   target domain (VEHICLE_SECURITY)
     * @param epoch    SessionInfo.epoch (raw bytes)
     * @param counter  monotonic counter (> car's last)
     * @param expires  expiry in the domain's clock (seconds)
     */
    static byte[] build(byte[] ourPub, byte[] k, String vin, int domain, byte[] epoch,
                        long counter, long expires, int action) throws Exception {
        int flags = 1 << FLAG_ENCRYPT_RESPONSE;
        byte[] meta = metadata(domain, vin, epoch, expires, counter, flags);
        byte[] aad = Session.sha256(meta);
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);

        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(aad);
        byte[] out = c.doFinal(rke(action));
        byte[] ct = Arrays.copyOfRange(out, 0, out.length - 16);
        byte[] tag = Arrays.copyOfRange(out, out.length - 16, out.length);

        byte[] gcm = new Proto()
            .bytes(GCM_EPOCH, epoch).bytes(GCM_NONCE, nonce)
            .uint(GCM_COUNTER, counter).fixed32(GCM_EXPIRES_AT, expires).bytes(GCM_TAG, tag).toBytes();
        byte[] keyId = new Proto().bytes(KI_PUBLIC_KEY, ourPub).toBytes();
        byte[] sigData = new Proto().bytes(SD_SIGNER_IDENTITY, keyId).bytes(SD_AES_GCM, gcm).toBytes();

        byte[] to = new Proto().uint(Session.DEST_DOMAIN, domain).toBytes();
        byte[] uuid = new byte[16];
        new SecureRandom().nextBytes(uuid);
        byte[] from = new Proto().bytes(Session.DEST_ROUTING, uuid).toBytes();

        return new Proto()
            .bytes(Session.RM_TO, to)
            .bytes(Session.RM_FROM, from)
            .bytes(10, ct)                    // RoutableMessage.protobuf_message_as_bytes = ciphertext
            .bytes(Session.RM_SIGNATURE_DATA, sigData)
            .uint(52, flags)                  // RoutableMessage.flags
            .bytes(Session.RM_UUID, uuid)
            .toBytes();
    }

    /** TLV metadata (tags ascending, each tag|len|value; 4-byte big-endian integers; 0xFF end). */
    static byte[] metadata(int domain, String vin, byte[] epoch, long expires, long counter, int flags) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        tlv(o, TAG_SIGNATURE_TYPE, new byte[]{(byte) SIGNATURE_TYPE_AES_GCM_PERSONALIZED});
        tlv(o, TAG_DOMAIN, new byte[]{(byte) domain});
        tlv(o, TAG_PERSONALIZATION, vin.getBytes("US-ASCII"));
        tlv(o, TAG_EPOCH, epoch);
        tlv(o, TAG_EXPIRES_AT, be32(expires));
        tlv(o, TAG_COUNTER, be32(counter));
        if (flags != 0) tlv(o, TAG_FLAGS, be32(flags));
        o.write(0xFF);
        return o.toByteArray();
    }

    private static void tlv(ByteArrayOutputStream o, int tag, byte[] v) {
        o.write(tag);
        o.write(v.length);
        o.write(v, 0, v.length);
    }

    static byte[] be32(long v) {
        return new byte[]{(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }
}
