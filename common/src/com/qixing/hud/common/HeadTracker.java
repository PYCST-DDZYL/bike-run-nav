package com.qixing.hud.common;

/**
 * Which way the head faces, for the position arrow on the glasses.
 *
 * <p>The glasses have a gyroscope but no compass, so they know how far the head turned but not
 * which way that is on the map, and the gyroscope drifts slowly. Every head turn is taken from
 * the gyroscope at once; the link to the map ("forward") comes from the way the rider is going:
 * <ul>
 *   <li>From the start the arrow follows the head, taking the way the head faces when the
 *       ride starts as the way the route goes. Once the rider has gone steadily straight on for
 *       a few seconds, "forward" is set to the real direction of travel at once (the rider may
 *       have started facing anywhere).</li>
 *   <li>After that, while running or riding steadily straight on and looking ahead (within
 *       {@link #ALIGN_MAX_DEG}), "forward" is pulled slowly (time constant {@link #TAU_MS}) to the
 *       direction of travel. That removes the gyroscope's drift; a look to the side changes
 *       nothing. Only a head held steadily turned for {@link #LOST_MS} of straight running counts
 *       as "forward is wrong" and sets it again.</li>
 *   <li>Standing still, the gyroscope alone carries the heading (it drifts a degree or so a
 *       minute).</li>
 * </ul>
 * The arrow only leans once the head is clearly turned ({@link #TILT_ON_DEG}) and goes back to
 * straight under {@link #TILT_OFF_DEG}: looking ahead it never wobbles left and right.
 *
 * <p>Pure Java (no Android), so it is tested on a computer. Not thread safe: one thread.
 */
public final class HeadTracker {
    /** How fast "forward" follows the direction of travel. */
    public static final double TAU_MS = 10000;
    /** Travel must have kept its direction (within {@link #STEADY_DEG}) this long to be used. */
    public static final long STEADY_MS = 3000;
    public static final double STEADY_DEG = 12;
    /** Minimum speed for the direction of travel to count, m/s (a slow walk). */
    public static final double MIN_SPEED = 1.2;
    /** A head turning faster than this, deg/s, is looking around: not used for alignment. */
    public static final double MAX_TURN_RATE = 25;
    /** A head turned further than this from the way of travel is looking aside: not used. */
    public static final double ALIGN_MAX_DEG = 15;
    /** The arrow leans once the head is turned this far, and is straight again under OFF. */
    public static final double TILT_ON_DEG = 12, TILT_OFF_DEG = 6;
    /** The first alignment counts as done once head and travel agree within this, degrees. */
    public static final double CONFIRM_DEG = 5;
    /** Steadily straight on, head steady, yet this long more than ALIGN_MAX_DEG off: realign. */
    public static final long LOST_MS = 20000;
    /** Head and travel must agree within CONFIRM_DEG this long before the heading is trusted. */
    public static final long CONFIRM_MS = 1000;
    /** Smoothing of the head (against stride rocking) and of the direction of travel, ms. */
    public static final double SMOOTH_MS = 400, COURSE_SMOOTH_MS = 1500;

    private boolean haveYaw, started;
    private double yaw;          // gyroscope heading, degrees, arbitrary zero
    private long yawAt;
    private double rate;         // smoothed turn rate, deg/s
    private double offset;       // head heading = yaw + offset
    private double courseRef = Double.NaN;
    private long steadySince, lastCourseAt;
    private boolean tilted;
    private boolean confirmed;
    private long offSince, closeSince;
    private double yawSm, courseSm;

    /** Forget everything (the gyroscope's zero may have changed, e.g. the sensor restarted). */
    public void reset() {
        haveYaw = false;
        started = false;
        confirmed = false;
        offSince = 0;
        closeSince = 0;
        rate = 0;
        courseRef = Double.NaN;
        tilted = false;
        lastCourseAt = 0;
    }

    /** A gyroscope heading sample, degrees clockwise (any zero), at time ms. */
    public void onYaw(double deg, long ms) {
        if (haveYaw) {
            double d = wrap(deg - yaw);
            long dt = ms - yawAt;
            if (Math.abs(d) > 120) {
                // Not a head turn (no head turns 120 degrees between two samples): the sensor
                // started over from a new zero. Take "forward" from travel again.
                started = false;
                confirmed = false;
                closeSince = 0;
                yawSm = deg;
            } else if (dt > 0 && dt < 1000) {
                // Smoothed (a running stride rocks the head a few degrees each step); the turn
                // rate of that tells a real head turn from the rocking.
                double before = yawSm;
                yawSm = wrap(yawSm + wrap(deg - yawSm) * Math.min(1, dt / SMOOTH_MS));
                double r = Math.abs(wrap(yawSm - before)) * 1000.0 / dt;
                rate += (r - rate) * Math.min(1, dt / 300.0);
            }
        } else {
            yawSm = deg;
        }
        yaw = deg;
        yawAt = ms;
        haveYaw = true;
    }

    /**
     * The way the rider is going (the map's "up"), degrees clockwise from north, at time ms.
     * Call it often (every frame is fine); moving: speed high enough and a real (not simulated)
     * position.
     */
    public void onCourse(double brg, double speed, boolean moving, long ms) {
        if (!haveYaw) return;
        if (!started) {
            offset = wrap(brg - yaw);
            started = true;
            courseSm = brg;
            courseRef = brg;
            steadySince = ms;
            lastCourseAt = ms;
            return;
        }
        long dt = lastCourseAt == 0 ? 0 : Math.min(1000, Math.max(0, ms - lastCourseAt));
        lastCourseAt = ms;
        courseSm = wrap(courseSm + wrap(brg - courseSm) * Math.min(1, dt / COURSE_SMOOTH_MS));
        boolean go = moving && speed >= MIN_SPEED;
        if (!go || Double.isNaN(courseRef) || Math.abs(wrap(courseSm - courseRef)) > STEADY_DEG) {
            courseRef = courseSm;
            steadySince = ms;
            offSince = 0;
            return;
        }
        if (ms - steadySince < STEADY_MS) return;
        if (rate > MAX_TURN_RATE) {
            offSince = 0;
            return;
        }
        // Smoothed head against smoothed travel: step rocking and GPS jitter average out.
        double err = wrap(courseSm - wrap(yawSm + offset));
        if (!confirmed) {
            // First time on a steady straight line: "forward" is the way of travel, at once.
            offset = wrap(offset + err);
            if (Math.abs(err) < CONFIRM_DEG) {
                if (closeSince == 0) closeSince = ms;
                if (ms - closeSince >= CONFIRM_MS) {
                    confirmed = true;
                    offSince = 0;
                }
            } else {
                closeSince = 0;
            }
            return;
        }
        if (Math.abs(err) > ALIGN_MAX_DEG) {
            // Looking aside. Nobody runs straight on for long with the head held steadily
            // turned far to a side, so if it lasts, "forward" is wrong: set it again.
            if (offSince == 0) offSince = ms;
            else if (ms - offSince > LOST_MS) {
                confirmed = false;
                closeSince = 0;
            }
            return;
        }
        offSince = 0;
        offset = wrap(offset + err * Math.min(1, dt / TAU_MS));
    }

    /** The arrow follows the head (from the start of a ride). */
    public boolean ready() {
        return haveYaw && started;
    }

    /** "Forward" has been set from the real direction of travel (not just assumed at the start). */
    public boolean aligned() {
        return ready() && confirmed;
    }

    /** Head heading, degrees clockwise from north (valid when ready()). */
    public double head() {
        return wrap(yaw + offset);
    }

    /**
     * How far the arrow turns from the map's up, degrees (negative: left), -180..180; 0 while the
     * head is (about) straight ahead or the heading is not known.
     */
    public double arrow(double mapUp) {
        if (!ready()) {
            tilted = false;
            return 0;
        }
        double rel = wrap(head() - mapUp);
        double a = Math.abs(rel);
        if (!tilted && a > TILT_ON_DEG) tilted = true;
        else if (tilted && a < TILT_OFF_DEG) tilted = false;
        return tilted ? rel : 0;
    }

    /** Degrees to -180..180. */
    public static double wrap(double d) {
        d = d % 360;
        if (d > 180) d -= 360;
        if (d <= -180) d += 360;
        return d;
    }

    /**
     * Gyroscope heading from a rotation matrix (row-major 3x3, device to world, world z up) of the
     * glasses: where the glasses point, i.e. the direction straight out of the display (device -z,
     * the way the wearer looks). Nodding or tilting the head does not change which way that is on
     * the ground, so looking down at the road does not turn the arrow. NaN when looking almost
     * straight up or down (no useful direction then; the last one is kept).
     */
    public static double yawFromMatrix(float[] r) {
        double x = -r[2], y = -r[5], z = -r[8];
        if (Math.abs(z) > 0.85) return Double.NaN;
        return wrap(Math.toDegrees(Math.atan2(x, y)));
    }
}
