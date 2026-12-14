package com.qixing.hud.phone;

import com.qixing.hud.common.Geo;

import java.util.ArrayList;
import java.util.List;

/** A computed route: polyline with cumulative distances plus the maneuvers along it. */
final class Route {
    static final class Step {
        String type = "", modifier = "", name = "";
        int exit;
        double lat, lon;
        double along;      // distance from route start to this maneuver, metres
        String code = "";  // arrow code for the glasses
        boolean silent;    // straight-on name changes we do not announce
    }

    static final class Match {
        int seg;
        double along;
        double off;
    }

    int id;
    double[] lat, lon, cum;
    final List<Step> steps = new ArrayList<>();
    /** Roads that meet the route at its junctions but are not taken: {lat, lon, bearing}. */
    final List<double[]> sideRoads = new ArrayList<>();
    static final int MAX_SIDE_ROADS = 4000;
    double totalDist, totalDur;
    String destName = "";
    double destLat, destLon;
    String profile = ""; // "bike", "foot" or "car"
    String sport = Router.RIDE; // what the user picked: Router.RIDE or Router.RUN
    /**
     * Road crossings on a running route, sorted along it: {along, kind, lat, lon}; kind has
     * Crossings.MAJOR and/or Crossings.SIGNALS set (0: a minor road). Filled in after the route
     * starts (it needs a second download); replaced, never modified.
     */
    volatile double[][] crossings = new double[0][];
    String raw = "";     // the routing server's response, kept so the ride can continue offline

    boolean run() {
        return Router.RUN.equals(sport);
    }

    int size() {
        return lat.length;
    }

    void buildCum() {
        int n = lat.length;
        cum = new double[n];
        for (int i = 1; i < n; i++) {
            cum[i] = cum[i - 1] + Geo.dist(lat[i - 1], lon[i - 1], lat[i], lon[i]);
        }
        totalDist = n > 0 ? cum[n - 1] : 0;
    }

    boolean endsNear(double destLat, double destLon, double metres) {
        int n = size();
        return n >= 2 && Geo.dist(lat[n - 1], lon[n - 1], destLat, destLon) <= metres;
    }

    boolean hasArrived(double along, double off, double fixLat, double fixLon) {
        double rem = Math.max(0, totalDist - along);
        int end = size() - 1;
        // The mapped road may end away from a building's pin. Check the actual fix against
        // that road endpoint as well as the pin; projection alone cannot establish arrival.
        if (rem < 20 && off < 30 && Geo.dist(fixLat, fixLon, lat[end], lon[end]) < 35) return true;
        double toDest = Geo.dist(fixLat, fixLon, destLat, destLon);
        // A short loop can start beside its destination, with most of the ride still ahead.
        double approach = Math.max(20, Math.min(300, totalDist * 0.1));
        return (toDest < 20 && rem < approach) || (rem < 40 && off < 40 && toDest < 45);
    }

    static double durationOrEstimate(double seconds, double metres) {
        return Double.isFinite(seconds) && seconds > 0 ? seconds : metres / 4.5;
    }

    /** Within this many metres of the route counts as back on it. */
    static final double REJOIN = 30;

    /** A part of the route pointing this many degrees away from the direction of travel... */
    static final double WRONG_WAY = 110;
    /** ...counts as this many metres further away than it is. */
    static final double WRONG_WAY_COST = 25;

    /** Projects a point onto the route. hint < 0 searches the whole route. */
    Match project(double la, double lo, int hint) {
        return project(la, lo, hint, Double.NaN);
    }

    /**
     * heading: the GPS direction of travel in degrees, NaN when unknown (slow or no bearing).
     * Where two parts of the route run close together in opposite directions (a U-shaped street,
     * an out-and-back), GPS noise could put the rider on the other part, 50-100 m further along or
     * back. Car navigation uses the heading to tell them apart; so does this.
     */
    Match project(double la, double lo, int hint, double heading) {
        if (hint < 0) {
            // First fix: on a round trip the start and the end are both nearby. Take the earliest
            // part of the route that is about as close as the best match, not the end of it.
            return projectRange(la, lo, 0, size() - 1, 15, Double.NaN);
        }
        Match m = projectRange(la, lo, Math.max(0, hint - 15), Math.min(size() - 1, hint + 400), 0, heading);
        if (m.off > REJOIN) {
            // Not on the stretch we expected: the rider may have come back to the route somewhere
            // else (a shortcut, a detour that rejoins further on, or turning back). Look at the
            // whole route, and move there only when the rider is clearly on it: on a loop another
            // leg can pass close by, and a rider who is simply off route must not jump onto it.
            Match g = projectRange(la, lo, 0, size() - 1, 0, heading);
            if (g.off <= REJOIN && g.off < m.off - 10) m = g;
            else if (m.off > 80 && g.off < m.off) m = g;
        }
        return m;
    }

    /** slack > 0: return the earliest segment within slack metres of the closest one. */
    private Match projectRange(double la, double lo, int from, int to, double slack, double heading) {
        Match best = new Match();
        best.off = Double.MAX_VALUE;
        double bestCost = Double.MAX_VALUE;
        if (size() < 2) {
            best.off = size() == 1 ? Geo.dist(la, lo, lat[0], lon[0]) : Double.MAX_VALUE;
            return best;
        }
        int n = Math.max(0, to - from);
        double[] off = new double[n], along = new double[n];
        double[] a = new double[2], b = new double[2];
        for (int i = from; i < to; i++) {
            Geo.toXY(la, lo, lat[i], lon[i], a);
            Geo.toXY(la, lo, lat[i + 1], lon[i + 1], b);
            double dx = b[0] - a[0], dy = b[1] - a[1];
            double len2 = dx * dx + dy * dy;
            double t = len2 <= 1e-9 ? 0 : -(a[0] * dx + a[1] * dy) / len2;
            if (t < 0) t = 0;
            else if (t > 1) t = 1;
            double qx = a[0] + t * dx, qy = a[1] + t * dy;
            off[i - from] = Math.sqrt(qx * qx + qy * qy);
            along[i - from] = cum[i] + t * (cum[i + 1] - cum[i]);
            double cost = off[i - from];
            if (!Double.isNaN(heading) && len2 > 1e-9) {
                double segBrg = Math.toDegrees(Math.atan2(dx, dy));
                double d = Math.abs(((segBrg - heading) % 360 + 360) % 360);
                if (Math.min(d, 360 - d) > WRONG_WAY) cost += WRONG_WAY_COST;
            }
            if (cost < bestCost) {
                bestCost = cost;
                best.off = off[i - from];
                best.seg = i;
                best.along = along[i - from];
            }
        }
        if (slack > 0) {
            for (int k = 0; k < n; k++) {
                if (off[k] <= best.off + slack) {
                    best.seg = from + k;
                    best.along = along[k];
                    best.off = off[k];
                    break;
                }
            }
        }
        return best;
    }

    /** Point and bearing at a distance along the route. out = {lat, lon, bearing}. */
    void pointAt(double d, double[] out) {
        int n = size();
        if (d <= 0 || n < 2) {
            out[0] = lat[0];
            out[1] = lon[0];
            out[2] = n < 2 ? 0 : Geo.bearing(lat[0], lon[0], lat[1], lon[1]);
            return;
        }
        if (d >= totalDist) {
            out[0] = lat[n - 1];
            out[1] = lon[n - 1];
            out[2] = Geo.bearing(lat[n - 2], lon[n - 2], lat[n - 1], lon[n - 1]);
            return;
        }
        int i = 0, hi = n - 2; // binary search: last i with cum[i] <= d
        while (i < hi) {
            int mid = (i + hi + 1) >>> 1;
            if (cum[mid] <= d) i = mid;
            else hi = mid - 1;
        }
        double segLen = cum[i + 1] - cum[i];
        double t = segLen <= 0 ? 0 : (d - cum[i]) / segLen;
        out[0] = lat[i] + t * (lat[i + 1] - lat[i]);
        out[1] = lon[i] + t * Geo.shortLonDelta(lon[i], lon[i + 1]);
        if (out[1] > 180) out[1] -= 360;
        else if (out[1] < -180) out[1] += 360;
        out[2] = Geo.bearing(lat[i], lon[i], lat[i + 1], lon[i + 1]);
    }

    double segBearing(int seg) {
        if (size() < 2) return 0;
        int i = Math.max(0, Math.min(seg, size() - 2));
        return Geo.bearing(lat[i], lon[i], lat[i + 1], lon[i + 1]);
    }
}
