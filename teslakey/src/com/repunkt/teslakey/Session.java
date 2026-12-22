package com.repunkt.teslakey;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Tesla BLE session handshake, verify-only. We send a SessionInfoRequest, the car returns a
 * SessionInfo plus an HMAC "session info" tag. We re-derive the shared key by ECDH and recompute
 * the tag; if it matches, our enrolled key and the whole crypto chain are proven — without sending
 * any command to the car.
 *
 * All steps follow Tesla's protocol.md and are checked against its published test vectors:
 *   K               = SHA1( ECDH_X(ourPriv, carPub) )[:16]        (AES-128 key)
 *   SESSION_INFO_KEY= HMAC-SHA256(K, "session info")
 *   metadata        = TLV{ SIGNATURE_TYPE=HMAC, PERSONALIZATION=VIN, CHALLENGE=uuid } + 0xFF
 *   tag             = HMAC-SHA256(SESSION_INFO_KEY, metadata || session_info_bytes)
 */
final class Session {
    // RoutableMessage / SessionInfo field numbers (universal_message.proto, signatures.proto)
    static final int RM_TO = 6, RM_FROM = 7, RM_SESSION_INFO_REQUEST = 14, RM_SESSION_INFO = 15,
        RM_SIGNATURE_DATA = 13, RM_STATUS = 12, RM_REQUEST_UUID = 50, RM_UUID = 51;
    static final int DEST_DOMAIN = 1, DEST_ROUTING = 2;
    static final int SIR_PUBLIC_KEY = 1;
    static final int DOMAIN_VEHICLE_SECURITY = 2;
    static final int SIG_SESSION_INFO_TAG = 6, HMAC_TAG = 1; // SignatureData.session_info_tag=6, HMAC_Signature_Data.tag=1
    static final int SI_COUNTER = 1, SI_PUBLIC_KEY = 2, SI_EPOCH = 3, SI_CLOCK = 4, SI_STATUS = 5;
    static final int STATUS_KEY_NOT_ON_WHITELIST = 1; // Session_Info_Status
    static final int STATUS_FAULT = 2; // MessageStatus.signed_message_fault
    // metadata tags
    static final int TAG_SIGNATURE_TYPE = 0, TAG_PERSONALIZATION = 2, TAG_CHALLENGE = 6;
    static final int SIGNATURE_TYPE_HMAC = 6;

    /** Builds the RoutableMessage asking the car for session info on the vehicle-security domain. */
    static byte[] sessionInfoRequest(byte[] ourPublicKeyRaw, byte[] uuid) {
        byte[] to = new Proto().uint(DEST_DOMAIN, DOMAIN_VEHICLE_SECURITY).toBytes();
        byte[] from = new Proto().bytes(DEST_ROUTING, uuid).toBytes();
        byte[] sir = new Proto().bytes(SIR_PUBLIC_KEY, ourPublicKeyRaw).toBytes();
        return new Proto()
            .bytes(RM_TO, to)
            .bytes(RM_FROM, from)
            .bytes(RM_SESSION_INFO_REQUEST, sir)
            .bytes(RM_UUID, uuid)
            .toBytes();
    }

    // --- result of parsing the response ---
    byte[] sessionInfo;   // raw bytes of RoutableMessage.session_info
    byte[] tag;           // signature_data.session_info_tag.tag
    byte[] requestUuid;   // echoed uuid
    int fault = -1;       // MessageStatus.signed_message_fault, if any
    byte[] carPublicKey;  // SessionInfo.publicKey
    byte[] epochBytes;    // SessionInfo.epoch (raw) — needed to sign commands
    long counter, clock;  // SessionInfo.counter and clock_time
    int status;           // SessionInfo.status: 1 = this key is not on the car's whitelist
    byte[] key;           // the derived AES-128 session key K (set by verify)

    /** Parses the car's RoutableMessage response. */
    static Session parse(byte[] rm) {
        Session s = new Session();
        s.sessionInfo = Pb.bytes(rm, RM_SESSION_INFO);
        byte[] sig = Pb.bytes(rm, RM_SIGNATURE_DATA);
        if (sig != null) {
            byte[] hmac = Pb.bytes(sig, SIG_SESSION_INFO_TAG);
            if (hmac != null) s.tag = Pb.bytes(hmac, HMAC_TAG);
        }
        s.requestUuid = Pb.bytes(rm, RM_REQUEST_UUID);
        byte[] status = Pb.bytes(rm, RM_STATUS);
        if (status != null) s.fault = (int) Pb.varint(status, STATUS_FAULT, -1);
        if (s.sessionInfo != null) {
            s.carPublicKey = Pb.bytes(s.sessionInfo, SI_PUBLIC_KEY);
            s.counter = Pb.varint(s.sessionInfo, SI_COUNTER, 0);
            s.epochBytes = Pb.bytes(s.sessionInfo, SI_EPOCH);
            s.clock = Pb.fixed32(s.sessionInfo, SI_CLOCK, 0) & 0xffffffffL;
            s.status = (int) Pb.varint(s.sessionInfo, SI_STATUS, 0); // 1 = key not on whitelist
        }
        return s;
    }

    /** Recomputes the session-info HMAC and returns whether it matches the car's tag. */
    boolean verify(PrivateKey ourPriv, String vin, byte[] uuid) throws Exception {
        if (sessionInfo == null || tag == null || carPublicKey == null) return false;
        byte[] x = ecdhX(ourPriv, carPublicKey);
        byte[] k = Arrays.copyOf(sha1(x), 16);
        key = k; // keep the session key for signing commands
        byte[] sik = hmacSha256(k, "session info".getBytes("US-ASCII"));
        byte[] meta = metadata(vin, uuid);
        byte[] expected = hmacSha256(sik, concat(meta, sessionInfo));
        return MessageDigest.isEqual(expected, tag);
    }

    /** TLV metadata: tags sorted ascending, each tag|len|value, terminated by 0xFF. */
    static byte[] metadata(String vin, byte[] challenge) throws Exception {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        tlv(o, TAG_SIGNATURE_TYPE, new byte[]{(byte) SIGNATURE_TYPE_HMAC});
        tlv(o, TAG_PERSONALIZATION, vin.getBytes("US-ASCII"));
        tlv(o, TAG_CHALLENGE, challenge);
        o.write(0xFF);
        return o.toByteArray();
    }

    private static void tlv(java.io.ByteArrayOutputStream o, int tag, byte[] v) {
        o.write(tag);
        o.write(v.length);
        o.write(v, 0, v.length);
    }

    /** ECDH on P-256; returns the shared X coordinate (32 bytes big-endian). */
    static byte[] ecdhX(PrivateKey ourPriv, byte[] carPub65) throws Exception {
        AlgorithmParameters ap = AlgorithmParameters.getInstance("EC");
        ap.init(new ECGenParameterSpec("secp256r1"));
        ECParameterSpec params = ap.getParameterSpec(ECParameterSpec.class);
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(carPub65, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(carPub65, 33, 65));
        ECPublicKey carPub = (ECPublicKey) KeyFactory.getInstance("EC")
            .generatePublic(new ECPublicKeySpec(new ECPoint(x, y), params));
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(ourPriv);
        ka.doPhase(carPub, true);
        return ka.generateSecret(); // 32-byte X for P-256
    }

    static byte[] sha1(byte[] b) throws Exception { return MessageDigest.getInstance("SHA-1").digest(b); }

    static byte[] sha256(byte[] b) throws Exception { return MessageDigest.getInstance("SHA-256").digest(b); }

    static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
