package com.qixing.hud.glasses;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Plays voice prompts the phone synthesized (16-bit mono PCM) on the glasses' speaker. */
final class VoicePlayer {
    private static final String TAG = "QixingHud";
    private final ExecutorService ex = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicInteger gen = new java.util.concurrent.atomic.AtomicInteger();
    private AudioTrack current; // player thread only

    /** Newest prompt wins: anything still playing is cut off, like the phone's QUEUE_FLUSH. */
    void play(String line) {
        final int g = gen.incrementAndGet();
        ex.execute(() -> {
            if (g != gen.get()) return; // a newer prompt is already waiting
            try {
                JSONObject j = new JSONObject(line);
                int rate = j.optInt("rate", 0);
                byte[] pcm = Base64.decode(j.optString("pcm", ""), Base64.DEFAULT);
                playPcm(g, pcm, rate);
            } catch (Throwable e) {
                Log.w(TAG, "voice: " + e);
                stop();
            }
        });
    }

    /** The clip playing or about to play (from the phone, by id). */
    private volatile int clipId = -1;

    /** A whole voice clip (16-bit mono PCM) from the phone. Newest wins, like play(). */
    void playClip(int id, byte[] pcm, int rate) {
        final int g = gen.incrementAndGet();
        clipId = id;
        ex.execute(() -> {
            if (g != gen.get()) return;
            try {
                playPcm(g, pcm, rate);
            } catch (Throwable e) {
                Log.w(TAG, "clip: " + e);
                stop();
            }
        });
    }

    /** The phone is saying this one itself (it came too late): do not play it here too. */
    void cancel(int id) {
        if (clipId == id) gen.incrementAndGet();
    }

    /**
     * A warning sound made here, for when there is no phone to send a voice prompt: falling
     * tones (link lost, played twice) or rising ones (link back).
     */
    void tone(boolean lost) {
        final int rate = 16000;
        int[] f = lost ? new int[]{988, 659, 0, 988, 659} : new int[]{659, 988};
        int each = rate * 180 / 1000;
        byte[] pcm = new byte[f.length * each * 2];
        for (int k = 0; k < f.length; k++) {
            for (int i = 0; i < each; i++) {
                double env = Math.min(1, Math.min(i, each - i) / (rate * 0.01)); // no clicks
                double v = f[k] == 0 ? 0 : Math.sin(2 * Math.PI * f[k] * i / rate) * 0.6 * env;
                short sv = (short) Math.round(v * 32767);
                int o = (k * each + i) * 2;
                pcm[o] = (byte) sv;
                pcm[o + 1] = (byte) (sv >> 8);
            }
        }
        final int g = gen.incrementAndGet();
        ex.execute(() -> {
            if (g != gen.get()) return;
            try {
                playPcm(g, pcm, rate);
            } catch (Throwable e) {
                Log.w(TAG, "tone: " + e);
                stop();
            }
        });
    }

    /** Plays 16-bit mono PCM on the player thread until done or replaced by a newer sound. */
    private void playPcm(int g, byte[] pcm, int rate) {
        if (rate < 4000 || rate > 48000 || pcm.length < 2 || pcm.length > 4 * 1024 * 1024) return;
        int len = pcm.length & ~1;
        stop();
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(len)
                .build();
        t.write(pcm, 0, len);
        t.play();
        current = t;
        // Release once it has finished (static tracks do not stop by themselves).
        long ms = len / 2 * 1000L / rate + 300;
        long until = System.currentTimeMillis() + ms;
        while (g == gen.get() && System.currentTimeMillis() < until) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                break;
            }
            if (ex.isShutdown()) break;
        }
        stop();
    }

    private void stop() {
        AudioTrack t = current;
        current = null;
        if (t == null) return;
        try {
            t.stop();
        } catch (Exception ignored) {
        }
        t.release();
    }

    void shutdown() {
        ex.shutdownNow();
    }
}
