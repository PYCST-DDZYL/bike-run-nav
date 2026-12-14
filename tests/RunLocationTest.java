package com.qixing.hud.phone;

import java.util.Random;

/**
 * Running with a vague GPS: the step detector keeps the position close to the truth, and keeps it
 * moving through a short GPS gap. A straight 1 km route, 3 m/s, one fix a second.
 */
public final class RunLocationTest {
    static final double LAT0 = 37.33, LON0 = -121.89, KY = 111320.0;
    /** The step speed is 10% off (stride not learned exactly): the test must hold anyway. */
    static double STRIDE_ERR = 1.1;

    public static void main(String[] args) {
        // ---- step pace: cadence from the steps, stride learned from good GPS
        StepPace p = new StepPace();
        long t = 1_000_000_000L;
        for (int i = 0; i < 400; i++) {
            t += (long) (1e9 / 2.8); // 2.8 steps a second
            p.onStep(t);
            if (i % 3 == 0) p.calibrate(3.0, 5, t);
        }
        check(Math.abs(p.cadence(t) - 2.8) < 0.05, "cadence " + p.cadence(t));
        check(Math.abs(p.speed(t) - 3.0) < 0.1, "speed from steps " + p.speed(t));
        check(p.speed(t + 2_000_000_000L) == 0, "stopped after 2 s without steps");
        StepPace q = new StepPace();
        q.onStep(t);
        q.calibrate(3.0, 25, t);
        check(q.stride == 1.0, "no learning from a vague fix");

        // ---- the position along the route with noisy fixes (accuracy 20 m, errors up to 18 m)
        double noSteps = maxError(false, 0);
        double withSteps = maxError(true, 0);
        System.out.printf("vague GPS: largest error %.1f m without steps, %.1f m with steps%n", noSteps, withSteps);
        check(withSteps < noSteps * 0.75, "steps steady the position: " + withSteps + " vs " + noSteps);
        check(withSteps < 12, "with steps within 12 m: " + withSteps);

        // ---- a 10 s gap in the fixes: steps carry the position on, the next fix is not counted twice
        double gap = maxError(true, 10);
        System.out.printf("10 s without GPS: largest error %.1f m with steps%n", gap);
        check(gap < 12, "through a 10 s gap within 12 m: " + gap);

        // ---- jogging on the spot at a red light: GPS says standing, the steps keep coming
        double ahead = jogOnTheSpot();
        System.out.printf("jogging on the spot 30 s: shown %.1f m ahead%n", ahead);
        check(ahead < 3, "no drifting past the junction while jogging on the spot: " + ahead);

        System.out.println("RunLocationTest passed");
    }

    /** Largest |shown - true| distance along the route over a 1 km run. */
    private static double maxError(boolean steps, int gapSeconds) {
        Route r = new Route();
        int n = 101;
        r.lat = new double[n];
        r.lon = new double[n];
        for (int i = 0; i < n; i++) {
            r.lat[i] = LAT0 + i * 10 / KY;
            r.lon[i] = LON0;
        }
        r.buildCum();
        Tracker tr = new Tracker();
        tr.minMove = 1.6;
        Random rnd = new Random(7);
        double v = 3.0, worst = 0;
        long ns = 1_000_000_000L;
        for (int s = 0; s < 300; s++) {
            double truth = s * v;
            ns += 1_000_000_000L;
            boolean inGap = gapSeconds > 0 && s >= 100 && s < 100 + gapSeconds;
            if (inGap) {
                if (steps) tr.coast(r, v * STRIDE_ERR, ns);
            } else {
                // Wandering fix: a slow drift plus jitter, as next to buildings.
                double err = 12 * Math.sin(s / 7.0) + rnd.nextGaussian() * 4;
                err = Math.max(-18, Math.min(18, err));
                double gpsSpd = Math.max(0, v + rnd.nextGaussian() * 0.8);
                tr.acc = 20;
                tr.stepSpd = steps ? v * STRIDE_ERR : 0;
                tr.update(r, LAT0 + (truth + err) / KY, LON0, gpsSpd, 0, ns);
            }
            if (s > 5) worst = Math.max(worst, Math.abs(tr.along - truth));
        }
        return worst;
    }

    /** Runs to 200 m, then jogs on the spot for 30 s; returns how far ahead of 200 m it shows. */
    private static double jogOnTheSpot() {
        Route r = new Route();
        int n = 101;
        r.lat = new double[n];
        r.lon = new double[n];
        for (int i = 0; i < n; i++) {
            r.lat[i] = LAT0 + i * 10 / KY;
            r.lon[i] = LON0;
        }
        r.buildCum();
        Tracker tr = new Tracker();
        tr.minMove = 1.6;
        Random rnd = new Random(3);
        long ns = 1_000_000_000L;
        double at = 0, worst = 0;
        for (int s = 0; s < 100; s++) {
            ns += 1_000_000_000L;
            boolean jogging = at >= 200;
            if (!jogging) at += 3;
            double err = rnd.nextGaussian() * 4;
            tr.acc = 15;
            tr.stepSpd = 2.7; // the step detector keeps counting either way
            tr.update(r, LAT0 + (at + err) / KY, LON0, jogging ? Math.abs(rnd.nextGaussian() * 0.3) : 3, 0, ns);
            if (jogging && s > 75) worst = Math.max(worst, tr.along - 200);
        }
        return worst;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
