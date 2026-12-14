package com.qixing.hud.phone;

import com.qixing.hud.common.Adpcm;

import java.util.List;

/**
 * Voice over a slow link: the 4-bit codec keeps speech recognisable and small, and a clip goes
 * out in small pieces the glasses confirm.
 */
public final class VoiceLinkTest {
    public static void main(String[] args) {
        // A 2.5 s "speech-like" signal at 24 kHz: a few harmonics with a changing envelope.
        int rate = 24000, n = rate * 5 / 2;
        short[] in = new short[n];
        for (int i = 0; i < n; i++) {
            double t = (double) i / rate, env = 0.5 + 0.5 * Math.sin(2 * Math.PI * 3 * t);
            double v = Math.sin(2 * Math.PI * 180 * t) + 0.5 * Math.sin(2 * Math.PI * 360 * t)
                    + 0.3 * Math.sin(2 * Math.PI * 900 * t) + 0.2 * Math.sin(2 * Math.PI * 2200 * t);
            in[i] = (short) (v * env * 9000);
        }
        short[] s8 = Adpcm.resample(in, rate, 8000);
        check(Math.abs(s8.length - n / 3) <= 1, "resampled length " + s8.length);
        byte[] enc = Adpcm.encode(s8);
        short[] dec = Adpcm.decode(enc);
        check(dec.length >= s8.length && dec.length <= s8.length + 1, "decoded length " + dec.length);
        double sig = 0, err = 0;
        for (int i = 0; i < s8.length; i++) {
            sig += (double) s8[i] * s8[i];
            err += (double) (s8[i] - dec[i]) * (s8[i] - dec[i]);
        }
        double snr = 10 * Math.log10(sig / Math.max(1, err));
        int pcm16at12k = 12000 * 2 * 5 / 2;
        System.out.printf("2.5 s prompt: %d B (was %d B), SNR %.1f dB%n", enc.length, pcm16at12k, snr);
        check(enc.length < pcm16at12k / 5, "at least 5x smaller: " + enc.length);
        check(snr > 15, "speech stays clear: SNR " + snr);
        check(Adpcm.decode(Adpcm.encode(new short[0])).length <= 1, "empty clip");

        // Pieces: about 0.4 s each, numbered, the last one marked by n.
        List<byte[]> parts = GlassesLink.chunks(7, 8000, enc);
        int expect = (enc.length + GlassesLink.CHUNK - 1) / GlassesLink.CHUNK;
        check(parts.size() == expect, "pieces " + parts.size());
        String first = new String(parts.get(0), java.nio.charset.StandardCharsets.UTF_8);
        check(first.startsWith("{\"type\":\"sayc\",\"id\":7,\"k\":0,\"n\":" + expect + ",\"rate\":8000,\"d\":\""), first.substring(0, 60));
        check(first.endsWith("\"}\n"), "one line per piece");
        check(first.length() < 2400, "piece small enough: " + first.length());
        // Confirmations from the glasses are read with plain string checks.
        String ack = "{\"type\":\"ack\",\"id\":7,\"k\":3,\"n\":5}";
        check(GlassesLink.intField(ack, "id") == 7 && GlassesLink.intField(ack, "k") == 3
                && GlassesLink.intField(ack, "n") == 5, "ack fields");
        check(GlassesLink.intField("{\"type\":\"ack\"}", "id") == -1, "missing field");
        check(GlassesLink.intField("{\"id\":-5}", "id") == -1, "negative refused");
        System.out.println("VoiceLinkTest passed");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
