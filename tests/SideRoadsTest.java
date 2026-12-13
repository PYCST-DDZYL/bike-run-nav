package com.qixing.hud.phone;

/** Junction side roads: the in/out roads are skipped and a divided road's twin junction merges. */
public final class SideRoadsTest {
    public static void main(String[] args) {
        Route r = new Route();
        double[] cross = {0, 90, 180, 270};
        // A four-way crossing: arriving from the south (in = 180), leaving north (out = 0).
        Router.addJunction(r, 37.335, -121.886, cross, 2, 0);
        check(r.sideRoads.size() == 2, "two side roads at a crossroads, got " + r.sideRoads.size());
        // The second carriageway of the same cross street, 12 m further north: nothing new.
        Router.addJunction(r, 37.335108, -121.886, cross, 2, 0);
        check(r.sideRoads.size() == 2, "twin junction merged, got " + r.sideRoads.size());
        // A junction 200 m on is kept.
        Router.addJunction(r, 37.3368, -121.886, new double[]{0, 180, 270}, 1, 0);
        check(r.sideRoads.size() == 3, "next junction kept, got " + r.sideRoads.size());
        // Invalid positions and bearings are ignored.
        Router.addJunction(r, 999, 999, cross, -1, -1);
        Router.addJunction(r, 37.34, -121.886, new double[]{Double.NaN, 400}, -1, -1);
        check(r.sideRoads.size() == 3, "invalid junctions ignored");
        System.out.println("SideRoadsTest passed");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
