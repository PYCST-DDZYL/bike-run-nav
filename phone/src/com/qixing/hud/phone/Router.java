package com.qixing.hud.phone;

import com.qixing.hud.common.L;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Free routing through public OSRM servers. Bicycle first, then walking, then car as last resort. */
final class Router {
    /** Profile ids: "bike", "foot", "car". */
    private static final String[][] SERVERS = {
            {"bike", "https://routing.openstreetmap.de/routed-bike/route/v1/driving/"},
            {"foot", "https://routing.openstreetmap.de/routed-foot/route/v1/driving/"},
            {"car", "https://router.project-osrm.org/route/v1/driving/"},
    };
    private static int nextId = 1;

    private Router() {}

    static String profileName(String id) {
        if ("foot".equals(id)) return L.t("步行", "Walking");
        if ("car".equals(id)) return L.t("驾车", "Driving");
        return L.t("骑行", "Cycling");
    }

    static Route fetch(double fromLat, double fromLon, double toLat, double toLon, String destName)
            throws IOException {
        IOException last = null;
        for (String[] s : SERVERS) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Route request superseded");
            String url = s[1] + String.format(Locale.US, "%.6f,%.6f;%.6f,%.6f", fromLon, fromLat, toLon, toLat)
                    + "?overview=full&geometries=polyline&steps=true&alternatives=false";
            try {
                return finish(Http.get(url), s[0], destName, toLat, toLon);
            } catch (IOException e) {
                last = e;
            } catch (Exception e) {
                last = new IOException(e.getMessage());
            }
        }
        throw last != null ? last : new IOException(L.t("没有可用的路线服务", "no routing service available"));
    }

    /** Rebuilds a route from a saved server response (used to continue a ride without network). */
    static Route fromSaved(String raw, String profile, String destName, double toLat, double toLon)
            throws Exception {
        return finish(raw, profile, destName, toLat, toLon);
    }

    private static Route finish(String raw, String profile, String destName, double toLat, double toLon)
            throws Exception {
        Route r = parse(raw);
        if (!r.endsNear(toLat, toLon, 500))
            throw new IOException(L.t("路线终点离目的地太远", "route ends too far from destination"));
        r.raw = raw;
        r.profile = profile;
        r.destName = destName == null ? "" : destName;
        r.destLat = toLat;
        r.destLon = toLon;
        synchronized (Router.class) {
            r.id = nextId++;
        }
        return r;
    }

    static Route parse(String body) throws Exception {
        JSONObject j = new JSONObject(body);
        if (!"Ok".equals(j.optString("code"))) {
            throw new IOException(L.t("路线服务返回：", "routing service says: ") + j.optString("code") + " " + j.optString("message"));
        }
        JSONObject r = j.getJSONArray("routes").getJSONObject(0);
        Route route = new Route();
        List<double[]> pts = decode(r.getString("geometry"));
        int n = pts.size();
        if (n < 2) throw new IOException(L.t("路线为空", "empty route"));
        route.lat = new double[n];
        route.lon = new double[n];
        for (int i = 0; i < n; i++) {
            route.lat[i] = pts.get(i)[0];
            route.lon[i] = pts.get(i)[1];
        }
        route.buildCum();
        if (!(route.totalDist > 0)) throw new IOException(L.t("路线为空", "empty route"));
        route.totalDur = Route.durationOrEstimate(r.optDouble("duration", 0), route.totalDist);

        JSONArray legs = r.getJSONArray("legs");
        // Where each maneuver sits along the route comes from summing OSRM's step distances, not
        // from snapping its location onto the line: a route that passes the same corner twice
        // (loops, out-and-back) would otherwise get turns out of order. Scaled to our geometry.
        double stepSum = 0;
        for (int li = 0; li < legs.length(); li++) {
            JSONArray steps = legs.getJSONObject(li).getJSONArray("steps");
            for (int i = 0; i < steps.length(); i++) stepSum += steps.getJSONObject(i).optDouble("distance", 0);
        }
        double scale = stepSum > 0 ? route.totalDist / stepSum : 1;
        double acc = 0;
        int hint = 0;
        for (int li = 0; li < legs.length(); li++) {
            JSONArray steps = legs.getJSONObject(li).getJSONArray("steps");
            for (int i = 0; i < steps.length(); i++) {
                JSONObject st = steps.getJSONObject(i);
                JSONObject man = st.getJSONObject("maneuver");
                JSONArray loc = man.getJSONArray("location");
                Route.Step s = new Route.Step();
                s.type = man.optString("type", "");
                s.modifier = man.optString("modifier", "");
                s.exit = man.optInt("exit", 0);
                s.name = st.optString("name", "");
                if (s.name.isEmpty()) s.name = st.optString("ref", "");
                s.lon = loc.getDouble(0);
                s.lat = loc.getDouble(1);
                if (stepSum > 0) {
                    s.along = Math.min(route.totalDist, acc * scale);
                } else {
                    Route.Match m = route.project(s.lat, s.lon, hint);
                    hint = m.seg;
                    s.along = m.along;
                }
                acc += st.optDouble("distance", 0);
                addSideRoads(route, st.optJSONArray("intersections"));
                s.code = Instr.code(s.type, s.modifier);
                s.silent = Instr.silent(s);
                route.steps.add(s);
            }
        }
        return route;
    }

    /**
     * OSRM lists every junction the route passes with the bearings of all roads there; "in" is the
     * road we arrive on and "out" the one we leave on. The others are the side roads the glasses
     * draw as short stubs, so a crossroads ahead looks like a crossroads.
     */
    static void addSideRoads(Route route, JSONArray xs) {
        if (xs == null) return;
        for (int k = 0; k < xs.length() && route.sideRoads.size() < Route.MAX_SIDE_ROADS; k++) {
            JSONObject x = xs.optJSONObject(k);
            if (x == null) continue;
            JSONArray loc = x.optJSONArray("location"), br = x.optJSONArray("bearings");
            if (loc == null || br == null || loc.length() < 2) continue;
            double[] b = new double[br.length()];
            for (int j = 0; j < b.length; j++) b[j] = br.optDouble(j, Double.NaN);
            addJunction(route, loc.optDouble(1, Double.NaN), loc.optDouble(0, Double.NaN), b,
                    x.optInt("in", -1), x.optInt("out", -1));
        }
    }

    /** One junction: every road except the one we arrive on (in) and the one we take (out). */
    static void addJunction(Route route, double la, double lo, double[] bearings, int in, int out) {
        if (!Coordinates.valid(la, lo)) return;
        for (int j = 0; j < bearings.length && route.sideRoads.size() < Route.MAX_SIDE_ROADS; j++) {
            if (j == in || j == out) continue;
            double b = bearings[j];
            if (Double.isNaN(b) || b < 0 || b > 360) continue;
            if (!nearDuplicate(route.sideRoads, la, lo, b)) route.sideRoads.add(new double[]{la, lo, b});
        }
    }

    /**
     * A divided road is two carriageways, so crossing it gives two junctions a few metres apart
     * with the same side roads. Drawn as they are, one cross street turns into parallel lines.
     */
    static boolean nearDuplicate(List<double[]> roads, double la, double lo, double b) {
        double kx = 111320 * Math.cos(Math.toRadians(la));
        for (double[] r : roads) {
            double dy = (r[0] - la) * 111320, dx = (r[1] - lo) * kx;
            if (dx * dx + dy * dy > 30 * 30) continue;
            double d = Math.abs(r[2] - b) % 360;
            if (Math.min(d, 360 - d) < 30) return true;
        }
        return false;
    }

    static List<double[]> decode(String enc) {
        List<double[]> out = new ArrayList<>();
        int[] index = {0};
        long lat = 0, lng = 0;
        while (index[0] < enc.length()) {
            lat += delta(enc, index);
            lng += delta(enc, index);
            double la = lat / 1e5, lo = lng / 1e5;
            if (!Coordinates.valid(la, lo)) throw new IllegalArgumentException("Invalid route coordinates");
            out.add(new double[]{la, lo});
        }
        return out;
    }

    private static long delta(String enc, int[] index) {
        long value = 0;
        for (int shift = 0; shift <= 25; shift += 5) {
            if (index[0] >= enc.length()) throw new IllegalArgumentException("Truncated route geometry");
            int b = enc.charAt(index[0]++) - 63;
            if (b < 0 || b > 63) throw new IllegalArgumentException("Invalid route geometry");
            value |= (long) (b & 31) << shift;
            if (b < 32) return (value & 1) != 0 ? ~(value >> 1) : value >> 1;
        }
        throw new IllegalArgumentException("Route coordinate is too long");
    }
}
