package com.qixing.hud.common;

/**
 * IMA ADPCM, mono: 4 bits a sample, so a voice prompt at 8 kHz is 4 KB a second (16-bit PCM at
 * 12 kHz was 24 KB). Over a slow Bluetooth link that is the difference between a prompt that
 * arrives in time and one that arrives after the turn.
 * Layout: 2 bytes first sample (little-endian), 1 byte step index, 1 byte 0, then two samples
 * a byte (low nibble first). Pure Java; the phone encodes, the glasses decode.
 */
public final class Adpcm {
    private Adpcm() {}

    private static final int[] INDEX = {-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8};
    private static final int[] STEP = {
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66,
            73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408,
            449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630,
            9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767};

    public static byte[] encode(short[] pcm) {
        int n = pcm.length;
        byte[] out = new byte[4 + (n + 1) / 2];
        if (n == 0) return out;
        int pred = pcm[0], index = 0;
        out[0] = (byte) pred;
        out[1] = (byte) (pred >> 8);
        out[2] = 0;
        for (int i = 1; i < n; i++) {
            int step = STEP[index];
            int diff = pcm[i] - pred;
            int code = 0;
            if (diff < 0) {
                code = 8;
                diff = -diff;
            }
            int delta = step >> 3;
            if (diff >= step) {
                code |= 4;
                diff -= step;
                delta += step;
            }
            if (diff >= step >> 1) {
                code |= 2;
                diff -= step >> 1;
                delta += step >> 1;
            }
            if (diff >= step >> 2) {
                code |= 1;
                delta += step >> 2;
            }
            pred += (code & 8) != 0 ? -delta : delta;
            pred = Math.max(-32768, Math.min(32767, pred));
            index = Math.max(0, Math.min(88, index + INDEX[code]));
            int o = 4 + (i - 1) / 2;
            if (((i - 1) & 1) == 0) out[o] = (byte) code;
            else out[o] |= (byte) (code << 4);
        }
        return out;
    }

    /** Samples encoded: the first one plus two a byte (the last nibble may be padding). */
    public static short[] decode(byte[] in) {
        if (in == null || in.length < 4) return new short[0];
        int count = 1 + (in.length - 4) * 2;
        short[] out = new short[count];
        int pred = (short) ((in[0] & 0xFF) | (in[1] << 8));
        int index = Math.max(0, Math.min(88, in[2] & 0xFF));
        out[0] = (short) pred;
        for (int i = 1; i < count; i++) {
            int b = in[4 + (i - 1) / 2] & 0xFF;
            int code = ((i - 1) & 1) == 0 ? b & 15 : b >> 4;
            int step = STEP[index];
            int delta = step >> 3;
            if ((code & 4) != 0) delta += step;
            if ((code & 2) != 0) delta += step >> 1;
            if ((code & 1) != 0) delta += step >> 2;
            pred += (code & 8) != 0 ? -delta : delta;
            pred = Math.max(-32768, Math.min(32767, pred));
            index = Math.max(0, Math.min(88, index + INDEX[code]));
            out[i] = (short) pred;
        }
        return out;
    }

    /** Any rate to targetRate: averaging over each output sample's span (a crude low-pass), mono. */
    public static short[] resample(short[] in, int rate, int targetRate) {
        if (rate == targetRate || in.length == 0) return in;
        int n = (int) ((long) in.length * targetRate / rate);
        short[] out = new short[Math.max(1, n)];
        double span = (double) rate / targetRate;
        for (int i = 0; i < out.length; i++) {
            double a = i * span, b = a + span;
            int s = (int) a, e = Math.min(in.length, Math.max(s + 1, (int) Math.ceil(b)));
            long sum = 0;
            for (int k = s; k < e; k++) sum += in[k];
            out[i] = (short) (sum / Math.max(1, e - s));
        }
        return out;
    }
}
