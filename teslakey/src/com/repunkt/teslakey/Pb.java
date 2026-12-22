package com.repunkt.teslakey;

/** A tiny protobuf reader: pull one field out of a serialized message. Enough to parse the car's
 *  RoutableMessage and SessionInfo responses without a protobuf library. */
final class Pb {

    /** The length-delimited (wire type 2) value of the first occurrence of `field`, or null. */
    static byte[] bytes(byte[] b, int field) {
        int i = 0;
        while (i < b.length) {
            long[] t = readVarint(b, i);
            int tag = (int) t[0]; i = (int) t[1];
            int f = tag >>> 3, w = tag & 7;
            if (w == 2) {
                long[] ln = readVarint(b, i); i = (int) ln[1];
                int len = (int) ln[0];
                if (f == field) {
                    byte[] out = new byte[len];
                    System.arraycopy(b, i, out, 0, len);
                    return out;
                }
                i += len;
            } else {
                i = skip(b, i, w);
            }
        }
        return null;
    }

    /** The varint (wire type 0) value of the first occurrence of `field`, or `def`. */
    static long varint(byte[] b, int field, long def) {
        int i = 0;
        while (i < b.length) {
            long[] t = readVarint(b, i);
            int tag = (int) t[0]; i = (int) t[1];
            int f = tag >>> 3, w = tag & 7;
            if (w == 0) {
                long[] v = readVarint(b, i); i = (int) v[1];
                if (f == field) return v[0];
            } else {
                i = skip(b, i, w);
            }
        }
        return def;
    }

    /** The fixed32 (wire type 5) value of the first occurrence of `field`, or `def`. */
    static long fixed32(byte[] b, int field, long def) {
        int i = 0;
        while (i < b.length) {
            long[] t = readVarint(b, i);
            int tag = (int) t[0]; i = (int) t[1];
            int f = tag >>> 3, w = tag & 7;
            if (w == 5) {
                long v = (b[i] & 0xffL) | ((b[i + 1] & 0xffL) << 8)
                       | ((b[i + 2] & 0xffL) << 16) | ((b[i + 3] & 0xffL) << 24);
                i += 4;
                if (f == field) return v;
            } else {
                i = skip(b, i, w);
            }
        }
        return def;
    }

    private static int skip(byte[] b, int i, int wire) {
        switch (wire) {
            case 0: return (int) readVarint(b, i)[1];
            case 1: return i + 8;
            case 5: return i + 4;
            case 2: {
                long[] ln = readVarint(b, i);
                return (int) ln[1] + (int) ln[0];
            }
            default: return b.length; // unknown wire type: stop
        }
    }

    /** Returns {value, nextIndex}. */
    private static long[] readVarint(byte[] b, int i) {
        long r = 0; int s = 0;
        while (true) {
            int x = b[i++] & 0xff;
            r |= (long) (x & 0x7f) << s;
            if ((x & 0x80) == 0) break;
            s += 7;
        }
        return new long[]{r, i};
    }
}
