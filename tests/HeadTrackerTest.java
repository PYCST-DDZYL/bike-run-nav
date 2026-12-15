package com.qixing.hud.phone;

import com.qixing.hud.common.HeadTracker;

import java.util.Random;

/**
 * The head-direction arrow on the glasses: it must never lean while the runner looks straight
 * ahead, and must show a real head turn at its real angle (45 left, 30 right, 160 left...).
 *
 * The world is simulated: the true head heading, a gyroscope with an unknown zero and drift,
 * head bob, and a noisy direction of travel from the phone.
 */
public class HeadTrackerTest {
    static final Random rnd = new Random(7);

    /** Simulation: 25 gyroscope samples and 10 course reports a second. */
    static final class Sim {
        final HeadTracker t = new HeadTracker();
        long ms = 1000;
        double zero = 137;        // the gyroscope's unknown zero, degrees
        double driftPerMin = 1.5; // gyroscope drift
        double bob = 3;           // head bob amplitude while running, degrees
        double courseNoise = 4;   // phone's direction of travel jitter, degrees
        double maxStraightLean;   // worst arrow while looking straight (after the start)

        /** Runs for sec seconds. head(tSec): true head heading; course: travel; speed m/s. */
        void run(double sec, java.util.function.DoubleUnaryOperator head, double course, double speed,
                 boolean lookingStraight) {
            int steps = (int) Math.round(sec * 25);
            double t0 = ms / 1000.0;
            for (int i = 0; i < steps; i++) {
                ms += 40;
                double ts = ms / 1000.0;
                zero += driftPerMin / 60.0 * 0.04;
                double b = speed > 0.5 ? bob * Math.sin(2 * Math.PI * 1.4 * ts) : 0;
                double trueHead = head.applyAsDouble(ts - t0) + b;
                t.onYaw(HeadTracker.wrap(trueHead + zero), ms);
                if (i % 2 == 0) {
                    double c = HeadTracker.wrap(course + rnd.nextGaussian() * courseNoise);
                    t.onCourse(c, speed, speed > 0.5, ms);
                    double a = t.arrow(course);
                    if (lookingStraight) maxStraightLean = Math.max(maxStraightLean, Math.abs(a));
                }
            }
        }

        double arrow(double course) {
            return t.arrow(course);
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        System.out.println("ok  " + what);
    }

    static double straight(double sec) {
        return 0;
    }

    public static void main(String[] a) {
        // 1. Ten minutes running straight north, looking ahead: the arrow never leans.
        Sim s = new Sim();
        s.run(10, x -> 0, 0, 3, false); // start: aligning
        check(s.t.aligned(), "forward set from the running direction after 10 s of running straight");
        s.maxStraightLean = 0;
        s.run(600, x -> 0, 0, 3, true);
        check(s.maxStraightLean == 0, "10 min straight ahead (head bob, GPS jitter, drift): arrow never leans, worst "
                + s.maxStraightLean);

        // 2. Glances show their real angle.
        double[][] looks = {{-45, 2}, {30, 2}, {-160, 3}, {90, 2}, {-20, 2}, {170, 3}};
        for (double[] l : looks) {
            final double ang = l[0];
            s.bob = 0;
            s.run(l[1], x -> ang * Math.min(1, x / 0.4), 0, 3, false); // turning takes 0.4 s
            double got = s.arrow(0);
            check(Math.abs(HeadTracker.wrap(got - ang)) <= 3, "look " + (ang < 0 ? "left " : "right ") + Math.abs(ang)
                    + ": arrow " + Math.round(got));
            s.bob = 3;
            s.maxStraightLean = 0;
            s.run(8, x -> ang * Math.max(0, 1 - x / 0.4), 0, 3, false); // and back
            s.run(30, x -> 0, 0, 3, true);
            check(s.maxStraightLean == 0, "  back to straight: arrow straight again");
        }

        // 3a. From the start, standing: the arrow follows the head at once (facing at start =
        //     the route's way).
        Sim f = new Sim();
        f.bob = 0;
        f.courseNoise = 0; // standing, the phone sends the route's own direction (no GPS jitter)
        f.run(3, x -> 0, 0, 0, false);
        check(f.t.ready() && f.arrow(0) == 0, "start, standing, looking ahead: arrow straight, already following");
        f.run(1, x -> -45 * Math.min(1, x / 0.4), 0, 0, false);
        check(Math.abs(f.arrow(0) + 45) <= 2, "start, standing, turn 45 left: arrow follows at once, reads " + Math.round(f.arrow(0)));

        // 3b. Started facing 90 degrees off the route (standing at the door): taken as forward
        //     until running, then put right within seconds, and never leans after that.
        Sim d = new Sim();
        d.run(20, x -> 90, 0, 0, false);
        check(d.arrow(0) == 0 && d.t.ready() && !d.t.aligned(), "start facing sideways, standing: following, not yet set from running");
        d.maxStraightLean = 0;
        d.run(8, x -> 0, 0, 3, false);
        check(d.t.aligned(), "  set from the running direction within 8 s of running");
        d.run(120, x -> 0, 0, 3, true);
        check(d.maxStraightLean == 0, "  then running straight: never leans, worst " + d.maxStraightLean);
        d.bob = 0;
        d.run(2, x -> -45, 0, 3, false);
        check(Math.abs(d.arrow(0) + 45) <= 3, "  and a 45 left glance reads " + Math.round(d.arrow(0)));

        // 4. Two minutes standing at a light (gyroscope alone, drifting 3 deg/min), then a glance.
        Sim w = new Sim();
        w.driftPerMin = 3;
        w.run(15, x -> 0, 0, 3, false);
        w.run(120, x -> 0, 0, 0, false);
        w.bob = 0;
        w.run(2, x -> -45, 0, 0, false);
        check(Math.abs(w.arrow(0) + 45) <= 8, "after 2 min standing (3 deg/min drift), 45 left reads " + Math.round(w.arrow(0)));
        w.bob = 3;
        w.maxStraightLean = 0;
        w.run(2, x -> 0, 0, 0, false);
        w.run(10, x -> 0, 0, 3, false);
        w.run(60, x -> 0, 0, 3, true);
        check(w.maxStraightLean == 0, "  running on: drift removed, arrow straight");

        // 5. Turning a corner: route turns from north to east, the runner turns too.
        Sim c = new Sim();
        c.run(15, x -> 0, 0, 3, false);
        c.run(2, x -> 45 * x, 0, 3, false); // turning the corner over 2 s
        c.maxStraightLean = 0;
        c.run(3, x -> 90, 90, 3, false);
        c.run(120, x -> 90, 90, 3, true);
        check(c.maxStraightLean == 0, "after a corner, running the new way: arrow straight");

        // 6. The sensor starts over from a new zero (screen off/on): no wrong lean, realigns.
        Sim r = new Sim();
        r.run(15, x -> 0, 0, 3, false);
        r.zero += 150;
        r.maxStraightLean = 0;
        r.run(60, x -> 0, 0, 3, true);
        check(r.maxStraightLean == 0 && r.t.aligned(), "sensor restart: never a wrong lean, set again from running");

        // 7. Somehow misaligned by 60 degrees (missed restart): fixed within half a minute of
        //    running straight, not left leaning for the rest of the run.
        Sim m = new Sim();
        m.run(15, x -> 0, 0, 3, false);
        m.zero += 60;
        m.run(30, x -> 0, 0, 3, false);
        m.maxStraightLean = 0;
        m.run(60, x -> 0, 0, 3, true);
        check(m.maxStraightLean == 0, "misaligned by 60: realigned, arrow straight after");

        // 8. A long look aside while running (10 s at 30 right) still reads about right at first.
        Sim l = new Sim();
        l.bob = 0;
        l.run(15, x -> 0, 0, 3, false);
        l.run(3, x -> 30, 0, 3, false);
        check(Math.abs(l.arrow(0) - 30) <= 4, "3 s look right 30 while running reads " + Math.round(l.arrow(0)));

        // 9. Heading from the glasses' orientation: nodding or tilting the head does not turn it.
        for (double h : new double[]{0, -30, 45, 160, -170}) {
            for (double pitch : new double[]{0, -35, 20}) {
                for (double roll : new double[]{0, 15, -20}) {
                    float[] m3 = matrix(h, pitch, roll);
                    double y = HeadTracker.yawFromMatrix(m3);
                    if (Math.abs(HeadTracker.wrap(y - h)) > 0.5)
                        throw new AssertionError("yaw " + h + " pitch " + pitch + " roll " + roll + " -> " + y);
                }
            }
        }
        check(true, "heading from orientation: right for every head turn, nod and tilt tried");
        System.out.println("HeadTrackerTest passed");
    }

    /**
     * Rotation matrix (device to world, row-major) of glasses worn facing heading h (clockwise
     * from north), nose pitched up by pitch, head rolled right by roll. Device axes: x to the
     * wearer's right, y up, z towards the wearer's face. World: x east, y north, z up.
     */
    static float[] matrix(double h, double pitch, double roll) {
        double H = Math.toRadians(h), P = Math.toRadians(pitch), R = Math.toRadians(roll);
        double[] f = {Math.sin(H) * Math.cos(P), Math.cos(H) * Math.cos(P), Math.sin(P)}; // forward
        double[] right0 = {Math.cos(H), -Math.sin(H), 0};
        double[] up0 = cross(right0, f);
        // roll about forward: right tips down towards the right shoulder
        double[] right = add(scale(right0, Math.cos(R)), scale(up0, -Math.sin(R)));
        double[] up = cross(right, f);
        double[] z = scale(f, -1);
        return new float[]{
                (float) right[0], (float) up[0], (float) z[0],
                (float) right[1], (float) up[1], (float) z[1],
                (float) right[2], (float) up[2], (float) z[2]};
    }

    static double[] cross(double[] a, double[] b) {
        return new double[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    static double[] add(double[] a, double[] b) {
        return new double[]{a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    }

    static double[] scale(double[] a, double k) {
        return new double[]{a[0] * k, a[1] * k, a[2] * k};
    }
}
