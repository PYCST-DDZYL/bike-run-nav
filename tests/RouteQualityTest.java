package com.qixing.hud.phone;

/** Plain-JDK checks for route endpoint and duration sanity checks. */
public final class RouteQualityTest {
    public static void main(String[] args) {
        Route r = new Route();
        r.lat = new double[]{37.7700, 37.7749};
        r.lon = new double[]{-122.4200, -122.4194};
        r.buildCum();
        if (!r.endsNear(37.7749, -122.4194, 500)) throw new AssertionError("matching endpoint");
        if (r.endsNear(37.80, -122.47, 500)) throw new AssertionError("wrong endpoint");
        if (Route.durationOrEstimate(120, 900) != 120) throw new AssertionError("server duration");
        if (Route.durationOrEstimate(0, 900) != 200) throw new AssertionError("missing duration");
        if (Route.durationOrEstimate(Double.NaN, 900) != 200) throw new AssertionError("invalid duration");
        checkArrival();
        checkStaleRefresh();
        System.out.println("RouteQualityTest OK");
    }

    private static void checkArrival() {
        Route loop = new Route();
        loop.lat = new double[]{37.7700, 37.7704, 37.7704, 37.7700, 37.7700};
        loop.lon = new double[]{-122.4200, -122.4200, -122.4196, -122.4196, -122.4200};
        loop.destLat = loop.lat[0];
        loop.destLon = loop.lon[0];
        loop.buildCum();
        if (loop.hasArrived(0, 0, loop.destLat, loop.destLon))
            throw new AssertionError("a short loop does not arrive at its starting fix");
        if (!loop.hasArrived(loop.totalDist, 0, loop.destLat, loop.destLon))
            throw new AssertionError("the same position counts once the loop is complete");
        if (loop.hasArrived(loop.totalDist, 100, loop.destLat + 0.001, loop.destLon))
            throw new AssertionError("a distant position projected onto the end cannot arrive");
        double roadEnd = loop.destLon;
        loop.destLon += 0.0009;
        if (!loop.hasArrived(loop.totalDist, 0, loop.destLat, roadEnd))
            throw new AssertionError("a reachable road endpoint can be offset from the pin");
    }

    private static void checkStaleRefresh() {
        Route r = new Route();
        r.lat = new double[]{37.7700, 37.7710, 37.7710, 37.7700};
        r.lon = new double[]{-122.4200, -122.4200, -122.41994, -122.41994};
        r.buildCum();
        Tracker tracker = new Tracker();
        tracker.update(r, 37.7701, -122.4200, 5, 0, 1_000_000_000L);
        Route.Match fix = tracker.update(r, 37.7705, -122.41994, 5, 0, 2_000_000_000L);
        double along = tracker.along, bearing = tracker.brg;
        if (fix.seg != 0) throw new AssertionError("heading must select the northbound leg");
        Route.Match refresh = tracker.update(r, 37.7705, -122.41994, 0, Double.NaN, 0);
        if (refresh != fix || tracker.along != along || tracker.brg != bearing)
            throw new AssertionError("refreshing without a fix must not rematch the route");
    }
}
