package com.qixing.hud.phone;

/**
 * Running speed from the phone's step detector. GPS speed is good under open sky, but next to
 * tall buildings, under trees or with the phone in a pocket the fixes wander and may stop for a
 * few seconds. Steps keep coming: cadence times stride length gives the speed, and the stride is
 * learned from GPS while GPS is good (so it fits this runner, at this pace).
 * Pure Java so it can be tested on a computer.
 */
final class StepPace {
    private final long[] t = new long[32];
    private int n, head;
    /** Metres per step; learned. 1 m is a typical jogging step. */
    double stride = 1.0;
    static final double MIN_STRIDE = 0.5, MAX_STRIDE = 2.2;
    /** Steps older than this do not count towards the cadence, seconds. */
    static final double WINDOW = 4;

    synchronized void onStep(long ns) {
        t[head] = ns;
        head = (head + 1) % t.length;
        if (n < t.length) n++;
    }

    synchronized void reset() {
        n = 0;
        head = 0;
    }

    /** Steps per second over the last few seconds; 0 when stopped (no step for 1.5 s). */
    synchronized double cadence(long nowNs) {
        if (n == 0) return 0;
        long last = t[(head - 1 + t.length) % t.length];
        if (nowNs - last > 1_500_000_000L) return 0;
        int count = 0;
        long first = last;
        for (int i = 0; i < n; i++) {
            long ts = t[(head - 1 - i + 2 * t.length) % t.length];
            if (nowNs - ts > WINDOW * 1e9) break;
            count++;
            first = ts;
        }
        if (count < 4 || last <= first) return 0;
        return (count - 1) / ((last - first) / 1e9);
    }

    /** Running speed from steps, m/s; 0 when unknown or stopped. */
    double speed(long nowNs) {
        return cadence(nowNs) * stride;
    }

    /** Learns the stride from a good GPS fix: clear sky and a steady run. */
    void calibrate(double gpsSpeed, double accuracy, long nowNs) {
        double c = cadence(nowNs);
        if (accuracy > 8 || gpsSpeed < 1.2 || gpsSpeed > 8 || c < 1.5) return;
        double s = Math.max(MIN_STRIDE, Math.min(MAX_STRIDE, gpsSpeed / c));
        stride = stride * 0.9 + s * 0.1;
    }
}
