package com.qixing.hud.phone;

import com.qixing.hud.common.Geo;

/**
 * Turns raw GPS fixes into the position shown to the rider, the way car navigation does.
 * <ul>
 * <li>On the route: the position is put on the route line ("snapped") and the heading follows the
 * road, so the arrow on the glasses sits on the line instead of wobbling 3-10 m around it.</li>
 * <li>The distance along the route is smoothed: predicted from the GPS speed, then pulled part of
 * the way towards each new fix. Countdowns to the next turn no longer jump back and forth.</li>
 * <li>Off the route: the raw fix and the GPS heading, unchanged.</li>
 * </ul>
 * Pure Java so it can be tested on a computer with real routes.
 */
final class Tracker {
    /** Within this distance of the route the rider is shown on the line. */
    static final double SNAP = 25;
    /** A fix this far from the prediction is taken as it is (a U-turn, a jump, a new route). */
    static final double RESET = 30;
    /** Standing still, GPS wobble smaller than this does not move the position. */
    static final double STILL = 6;

    double along = -1;   // smoothed distance along the route, metres
    double lat, lon;     // position to show
    double brg;          // heading to show, degrees
    boolean snapped;

    /**
     * Below this speed (m/s) the GPS heading is not trusted. Phones report a usable heading from
     * jogging pace on; running sets it lower than riding (Route.run()).
     */
    double minMove = 2;
    /**
     * Set before each update while running with the step detector: the fix's accuracy (m) and the
     * speed from steps (m/s, 0: none). The steps then carry the position forward, and a vague fix
     * only nudges it, instead of pulling it 10-20 m to wherever the fix wandered.
     */
    double acc = 10, stepSpd;

    private Route route;
    private Route.Match match;
    private long lastNs;
    private final double[] a = new double[3], b = new double[3];

    void reset() {
        route = null;
        match = null;
        along = -1;
        lastNs = 0;
    }

    /**
     * @param spd    ground speed from GPS, m/s
     * @param gpsBrg GPS heading in degrees, or NaN when there is none
     * @param nowNs  monotonic time of this fix in nanoseconds
     */
    Route.Match update(Route r, double la, double lo, double spd, double gpsBrg, long nowNs) {
        // A refresh may update the HUD clock or GPS indicator, but it is not a new position.
        if (r == route && match != null && nowNs == 0) return match;
        if (r != route) {
            reset();
            route = r;
        }
        Route.Match m = r.project(la, lo, match == null ? -1 : match.seg,
                spd > minMove ? gpsBrg : Double.NaN);
        match = m;
        double routeBrg = bearingAround(r, m.along);
        // Riding the route the wrong way (turned back): predict backwards and keep the GPS heading.
        boolean backwards = !Double.isNaN(gpsBrg) && spd > minMove && angle(gpsBrg, routeBrg) > 120;
        snapped = m.off <= SNAP;
        if (!snapped || along < 0) {
            along = m.along;
        } else if (nowNs > lastNs) {
            double dt = Math.min(3, (nowNs - lastNs) / 1e9);
            // Steps count only while GPS also says "moving": a runner jogging on the spot at a red
            // light keeps stepping, and must not drift forward past the junction.
            boolean steps = stepSpd > 0 && spd > 0.8;
            double v = steps && (acc > 12 || spd < minMove) ? stepSpd : spd;
            double pred = along + (backwards ? -v : v) * dt;
            double diff = m.along - pred;
            double prev = along;
            double reset = steps ? Math.max(RESET, acc * 1.5) : RESET;
            double k = steps ? (acc <= 8 ? 0.5 : acc <= 15 ? 0.2 : 0.08)
                    : spd < 0.8 ? 0.25 : 0.5; // standing still: GPS noise, not movement
            boolean standing = spd < 0.8;
            if (Math.abs(diff) > reset) along = m.along;
            else if (standing && Math.abs(diff) < STILL) along = prev; // jitter while waiting: hold
            else along = pred + k * diff;
            // Riding forward, the distance to the next turn only counts down: a small step back is
            // GPS noise. A real turn-around shows up as "backwards" or as a jump beyond RESET.
            // (Not while standing: there the hold above handles noise, and a one-way rule would
            // let every forward wobble through and creep the position past a junction.)
            if (!backwards && !standing && along < prev && prev - along < 10) along = prev;
        }
        along = Math.max(0, Math.min(r.totalDist, along));
        if (nowNs > 0) lastNs = nowNs; // 0: the same fix processed again, no time has passed
        if (snapped) {
            r.pointAt(along, a);
            lat = a[0];
            lon = a[1];
            brg = backwards ? gpsBrg : bearingAround(r, along);
        } else {
            lat = la;
            lon = lo;
            brg = !Double.isNaN(gpsBrg) && spd > 1.5 ? gpsBrg : routeBrg;
        }
        return m;
    }

    /**
     * No fix for a while, but the steps say the runner is still going: carry the position along
     * the route by that much (only while on the route). The next fix corrects it.
     */
    void coast(Route r, double metres, long nowNs) {
        if (r != route || along < 0 || !snapped || !(metres > 0)) return;
        along = Math.min(r.totalDist, along + metres);
        // The next fix predicts from now on, not from the last fix: no counting this twice.
        if (nowNs > lastNs) lastNs = nowNs;
        r.pointAt(along, a);
        lat = a[0];
        lon = a[1];
        brg = bearingAround(r, along);
    }

    /**
     * True when the rider is moving away from the route: the GPS direction of travel points away
     * from the nearest route point (a missed turn, or a turn one street early). Uses the GPS heading,
     * which is much steadier than the position, so a noisy fix beside the route does not count.
     */
    boolean movingAway(Route r, Route.Match m, double la, double lo, double spd, double gpsBrg, double minOff) {
        if (Double.isNaN(gpsBrg) || spd < minMove || m.off < minOff) return false;
        r.pointAt(m.along, a);
        double away = Geo.bearing(a[0], a[1], la, lo);
        return angle(gpsBrg, away) < 50;
    }

    /** Direction of the road around a point, from 8 m before to 8 m after: steady on curves. */
    private double bearingAround(Route r, double d) {
        r.pointAt(d - 8, a);
        r.pointAt(d + 8, b);
        if (Math.abs(a[0] - b[0]) < 1e-9 && Math.abs(a[1] - b[1]) < 1e-9) return a[2];
        return Geo.bearing(a[0], a[1], b[0], b[1]);
    }

    private static double angle(double x, double y) {
        double d = Math.abs(((x - y) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }
}
