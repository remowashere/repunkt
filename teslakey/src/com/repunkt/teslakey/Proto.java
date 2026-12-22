package com.repunkt.teslakey;

import java.io.ByteArrayOutputStream;

/**
 * A tiny protobuf writer — just enough to hand-build Tesla's VCSEC pairing message, so we need no
 * protobuf library. Field numbers and enum values are taken verbatim from Tesla's vcsec.proto,
 * keys.proto and signatures.proto (teslamotors/vehicle-command, protocol.md).
 *
 * The pairing message (sent over BLE to add this phone as a key) is a VCSEC.ToVCSECMessage:
 *
 *   ToVCSECMessage {
 *     signedMessage = 1: SignedMessage {
 *       protobufMessageAsBytes = 2: <UnsignedMessage, below>
 *       signatureType = 3: SIGNATURE_TYPE_PRESENT_KEY (2)   // "present key": no signature, card tap approves
 *     }
 *   }
 *   UnsignedMessage {
 *     WhitelistOperation = 16: WhitelistOperation {
 *       addKeyToWhitelistAndAddPermissions = 5: PermissionChange {
 *         key = 1: PublicKey { PublicKeyRaw = 1: <65-byte 0x04||X||Y> }
 *         keyRole = 4: Keys.Role (ROLE_DRIVER 3, or ROLE_OWNER 2)
 *       }
 *       metadataForKey = 6: KeyMetadata { keyFormFactor = 1: KEY_FORM_FACTOR_ANDROID_DEVICE (7) }
 *     }
 *   }
 */
final class Proto {
    // enum values (verbatim from the .proto files)
    static final int ROLE_OWNER = 2, ROLE_DRIVER = 3;
    static final int KEY_FORM_FACTOR_ANDROID_DEVICE = 7;
    static final int SIGNATURE_TYPE_PRESENT_KEY = 2;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    byte[] toBytes() { return out.toByteArray(); }

    /** A length-delimited field (wire type 2): an embedded message or a bytes value. */
    Proto bytes(int field, byte[] value) {
        varint((field << 3) | 2);
        varint(value.length);
        out.write(value, 0, value.length);
        return this;
    }

    /** A varint field (wire type 0): an enum or integer. */
    Proto uint(int field, long value) {
        varint((field << 3) | 0);
        varint(value);
        return this;
    }

    /** A fixed32 field (wire type 5): 4 bytes little-endian. */
    Proto fixed32(int field, long value) {
        varint((field << 3) | 5);
        out.write((int) (value & 0xff));
        out.write((int) ((value >> 8) & 0xff));
        out.write((int) ((value >> 16) & 0xff));
        out.write((int) ((value >> 24) & 0xff));
        return this;
    }

    private void varint(long v) {
        while ((v & ~0x7fL) != 0) {
            out.write((int) ((v & 0x7f) | 0x80));
            v >>>= 7;
        }
        out.write((int) (v & 0x7f));
    }

    /** Builds the full VCSEC pairing message for our 65-byte uncompressed public key. */
    static byte[] pairingMessage(byte[] publicKeyRaw, int role) {
        byte[] publicKey = new Proto().bytes(1, publicKeyRaw).toBytes();          // PublicKey
        byte[] permission = new Proto().bytes(1, publicKey).uint(4, role).toBytes(); // PermissionChange
        byte[] metadata = new Proto().uint(1, KEY_FORM_FACTOR_ANDROID_DEVICE).toBytes(); // KeyMetadata
        byte[] whitelist = new Proto().bytes(5, permission).bytes(6, metadata).toBytes(); // WhitelistOperation
        byte[] unsigned = new Proto().bytes(16, whitelist).toBytes();            // UnsignedMessage
        byte[] signed = new Proto().bytes(2, unsigned).uint(3, SIGNATURE_TYPE_PRESENT_KEY).toBytes(); // SignedMessage
        return new Proto().bytes(1, signed).toBytes();                           // ToVCSECMessage
    }
}
