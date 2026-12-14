package com.qixing.hud.phone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.Arrays;

/**
 * Finds where a running route crosses a road, so the runner can be warned before stepping onto it.
 * The routing server does not say where a footpath crosses a street, so the roads near the route
 * come from OpenStreetMap (the free Overpass service) and the crossings are worked out here:
 * <ul>
 * <li>A crossing is where the route line cuts a road line at an angle (not where it runs along
 * the road, as a route on a road without mapped pavements does). Driveways, parking aisles and
 * footpaths are not roads here.</li>
 * <li>Roads on bridges or in tunnels are not crossed, and neither is anything under a bridge or
 * over a tunnel the route itself takes.</li>
 * <li>A crossing of a main road (or one with three or more lanes) is "major"; one with traffic
 * lights within 25 m is "signals". Crossings within 20 m of each other (both sides of a junction,
 * or a dual carriageway) count as one.</li>
 * </ul>
 * Pure Java apart from org.json, so it is tested on a computer with real Overpass data.
 */
final class Crossings {
    static final int MAJOR = 1, SIGNALS = 2;

    private static final String[] SERVERS = {
            "https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
    };

    private static final Set<String> ROADS = new HashSet<>(Arrays.asList(
            "motorway", "motorway_link", "trunk", "trunk_link", "primary", "primary_link",
            "secondary", "secondary_link", "tertiary", "tertiary_link", "unclassified",
            "residential", "living_street", "road", "busway"));
    private static final Set<String> MAJOR_ROADS = new HashSet<>(Arrays.asList(
            "motorway", "motorway_link", "trunk", "trunk_link", "primary", "primary_link",
            "secondary", "secondary_link", "tertiary", "tertiary_link"));

    /** Crossings closer together than this along the route are one. */
    static final double MERGE = 20;
    /** The route meets a road at least this steeply to cross it, degrees. */
    static final double MIN_ANGLE = 35;

    private Crossings() {}

    /** Downloads the roads near the route and returns its crossings. Network; not on the UI thread. */
    static double[][] fetch(Route r) throws IOException {
        String q = query(r);
        IOException last = null;
        for (String url : SERVERS) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("superseded");
            try {
                return find(r, Http.post(url, "data=" + Http.enc(q)));
            } catch (IOException e) {
                last = e;
            } catch (Exception e) {
                last = new IOException(String.valueOf(e.getMessage()));
            }
        }
        throw last != null ? last : new IOException("no crossing service");
    }

    /** Overpass query: highways within 15 m of the route, and the traffic lights on them. */
    static String query(Route r) {
        StringBuilder line = new StringBuilder();
        int n = r.size();
        // The route's own points, thinned to one every few metres (the server's line follows the
        // road shape already; extra points only make the query longer).
        double step = Math.max(8, r.totalDist / 800);
        double lastLa = Double.NaN, lastLo = Double.NaN;
        for (int i = 0; i < n; i++) {
            boolean end = i == n - 1;
            if (!end && !Double.isNaN(lastLa)
                    && com.qixing.hud.common.Geo.dist(lastLa, lastLo, r.lat[i], r.lon[i]) < step) continue;
            if (line.length() > 0) line.append(',');
            line.append(String.format(Locale.US, "%.6f,%.6f", r.lat[i], r.lon[i]));
            lastLa = r.lat[i];
            lastLo = r.lon[i];
        }
        String l = line.toString();
        // Traffic lights are nodes of those same ways (on the road, or on the crossing footway
        // the route takes), so they need no second search along the route.
        return "[out:json][timeout:40];"
                + "way(around:15," + l + ")[highway]->.w;.w out tags geom;"
                + "node(w.w)[~\"^(highway|crossing)$\"~\"^traffic_signals$\"];out;";
    }

    static boolean yes(JSONObject tags, String k) {
        String v = tags.optString(k, "no");
        return !v.isEmpty() && !"no".equals(v);
    }

    /** One OpenStreetMap way near the route. */
    static final class Way {
        double[] lat, lon;
        String highway = "";
        boolean layered; // bridge or tunnel
        boolean area;
        int lanes;
    }

    /** Crossings of the route, from an Overpass answer: {along, kind, lat, lon}, sorted. */
    static double[][] find(Route r, String overpassJson) throws Exception {
        JSONArray els = new JSONObject(overpassJson).getJSONArray("elements");
        List<Way> ways = new ArrayList<>();
        List<double[]> signals = new ArrayList<>();
        for (int e = 0; e < els.length(); e++) {
            JSONObject el = els.getJSONObject(e);
            JSONObject tags = el.optJSONObject("tags");
            if (tags == null) tags = new JSONObject();
            if ("node".equals(el.optString("type"))) {
                signals.add(new double[]{el.optDouble("lat"), el.optDouble("lon")});
                continue;
            }
            JSONArray g = el.optJSONArray("geometry");
            if (g == null || g.length() < 2) continue;
            Way w = new Way();
            w.lat = new double[g.length()];
            w.lon = new double[g.length()];
            boolean ok = true;
            for (int k = 0; k < g.length(); k++) {
                JSONObject p = g.optJSONObject(k);
                if (p == null) {
                    ok = false;
                    break;
                }
                w.lat[k] = p.optDouble("lat");
                w.lon[k] = p.optDouble("lon");
            }
            if (!ok) continue;
            w.highway = tags.optString("highway", "");
            w.layered = yes(tags, "bridge") || yes(tags, "tunnel");
            w.area = "yes".equals(tags.optString("area"));
            try {
                w.lanes = Integer.parseInt(tags.optString("lanes", "0").split(";")[0].trim());
            } catch (NumberFormatException ignored) {
            }
            ways.add(w);
        }
        // The route itself runs on mapped ways: an answer without any is a server failing
        // quietly (some mirrors answer "OK" with nothing in it), not a route with no crossings.
        if (ways.isEmpty()) throw new IOException("map answer has no roads");
        return find(r, ways, signals);
    }

    /** Crossings of the route with these ways; signals are traffic lights as {lat, lon}. */
    static double[][] find(Route r, List<Way> ways, List<double[]> signalsLatLon) {
        // Local flat metres around the route start.
        final double lat0 = r.lat[0], lon0 = r.lon[0];
        final double ky = 111320.0, kx = 111320.0 * Math.cos(Math.toRadians(lat0));
        int n = r.size();
        double[] rx = new double[n], ry = new double[n];
        for (int i = 0; i < n; i++) {
            rx[i] = (r.lon[i] - lon0) * kx;
            ry[i] = (r.lat[i] - lat0) * ky;
        }
        // Route segments by 50 m grid cell, so each road segment is tested only against nearby ones.
        final double cell = 50;
        Map<Long, List<Integer>> grid = new HashMap<>();
        for (int i = 0; i + 1 < n; i++) {
            long x0 = (long) Math.floor(Math.min(rx[i], rx[i + 1]) / cell), x1 = (long) Math.floor(Math.max(rx[i], rx[i + 1]) / cell);
            long y0 = (long) Math.floor(Math.min(ry[i], ry[i + 1]) / cell), y1 = (long) Math.floor(Math.max(ry[i], ry[i + 1]) / cell);
            if ((x1 - x0 + 1) * (y1 - y0 + 1) > 400) continue;
            for (long gx = x0; gx <= x1; gx++)
                for (long gy = y0; gy <= y1; gy++)
                    grid.computeIfAbsent(gx * 1000003L + gy, k -> new ArrayList<>()).add(i);
        }

        List<double[][]> roads = new ArrayList<>();      // road polylines (x/y pairs)
        List<Integer> roadKind = new ArrayList<>();
        List<double[][]> overpasses = new ArrayList<>(); // bridges and tunnels of any kind
        for (Way w : ways) {
            if (w.lat == null || w.lat.length < 2) continue;
            double[][] pl = new double[w.lat.length][];
            for (int k = 0; k < pl.length; k++)
                pl[k] = new double[]{(w.lon[k] - lon0) * kx, (w.lat[k] - lat0) * ky};
            if (w.layered) {
                overpasses.add(pl);
                continue;
            }
            if (!ROADS.contains(w.highway) || w.area) continue;
            roads.add(pl);
            roadKind.add(MAJOR_ROADS.contains(w.highway) || w.lanes >= 3 ? MAJOR : 0);
        }
        List<double[]> signals = new ArrayList<>();
        for (double[] s : signalsLatLon) signals.add(new double[]{(s[1] - lon0) * kx, (s[0] - lat0) * ky});

        List<double[]> found = new ArrayList<>(); // {along, kind, x, y}
        for (int w = 0; w < roads.size(); w++) {
            double[][] pl = roads.get(w);
            for (int k = 0; k + 1 < pl.length; k++) {
                double ax = pl[k][0], ay = pl[k][1], bx = pl[k + 1][0], by = pl[k + 1][1];
                Set<Integer> cand = new HashSet<>();
                long x0 = (long) Math.floor((Math.min(ax, bx) - 3) / cell), x1 = (long) Math.floor((Math.max(ax, bx) + 3) / cell);
                long y0 = (long) Math.floor((Math.min(ay, by) - 3) / cell), y1 = (long) Math.floor((Math.max(ay, by) + 3) / cell);
                if ((x1 - x0 + 1) * (y1 - y0 + 1) > 400) continue; // absurdly long segment
                for (long gx = x0; gx <= x1; gx++)
                    for (long gy = y0; gy <= y1; gy++) {
                        List<Integer> l = grid.get(gx * 1000003L + gy);
                        if (l != null) cand.addAll(l);
                    }
                for (int i : cand) {
                    double[] hit = cut(rx[i], ry[i], rx[i + 1], ry[i + 1], ax, ay, bx, by);
                    if (hit == null) continue;
                    double ang = acuteAngle(rx[i + 1] - rx[i], ry[i + 1] - ry[i], bx - ax, by - ay);
                    if (ang < MIN_ANGLE) continue; // running along the road, not across it
                    double px = rx[i] + hit[0] * (rx[i + 1] - rx[i]), py = ry[i] + hit[0] * (ry[i + 1] - ry[i]);
                    if (onOverpass(overpasses, px, py, rx[i + 1] - rx[i], ry[i + 1] - ry[i])) continue;
                    double along = r.cum[i] + hit[0] * (r.cum[i + 1] - r.cum[i]);
                    found.add(new double[]{along, roadKind.get(w), px, py});
                }
            }
        }
        Collections.sort(found, (a, b) -> Double.compare(a[0], b[0]));

        List<double[]> out = new ArrayList<>();
        for (double[] f : found) {
            int kind = (int) f[1];
            for (double[] s : signals) if (Math.hypot(s[0] - f[2], s[1] - f[3]) < 25) kind |= SIGNALS;
            double[] prev = out.isEmpty() ? null : out.get(out.size() - 1);
            if (prev != null && f[0] - prev[0] < MERGE) {
                prev[1] = (int) prev[1] | kind;
                continue;
            }
            out.add(new double[]{f[0], kind, f[3] / ky + lat0, f[2] / kx + lon0});
        }
        return out.toArray(new double[0][]);
    }

    /**
     * Where segment p0-p1 meets segment a-b, as {t along p, u along a-b}, or null. Ends count with
     * 2 m to spare: the route often passes exactly through a junction node, where a road ends.
     */
    static double[] cut(double p0x, double p0y, double p1x, double p1y,
                        double ax, double ay, double bx, double by) {
        double dx = p1x - p0x, dy = p1y - p0y, ex = bx - ax, ey = by - ay;
        double den = dx * ey - dy * ex;
        double lp = Math.hypot(dx, dy), la = Math.hypot(ex, ey);
        if (lp < 1e-6 || la < 1e-6 || Math.abs(den) < 1e-9 * lp * la) return null;
        double t = ((ax - p0x) * ey - (ay - p0y) * ex) / den;
        double u = ((ax - p0x) * dy - (ay - p0y) * dx) / den;
        double tt = 2 / lp, tu = 2 / la;
        if (t < -tt || t > 1 + tt || u < -tu || u > 1 + tu) return null;
        return new double[]{Math.max(0, Math.min(1, t)), u};
    }

    /** 0..90 degrees between two directions, ignoring which way each one points. */
    static double acuteAngle(double ax, double ay, double bx, double by) {
        double a = Math.toDegrees(Math.abs(Math.atan2(ax * by - ay * bx, ax * bx + ay * by)));
        return a > 90 ? 180 - a : a;
    }

    /** True when the route at (px, py), heading (dx, dy), is itself on a bridge or in a tunnel. */
    private static boolean onOverpass(List<double[][]> overpasses, double px, double py, double dx, double dy) {
        for (double[][] pl : overpasses) {
            for (int k = 0; k + 1 < pl.length; k++) {
                double ax = pl[k][0], ay = pl[k][1], bx = pl[k + 1][0], by = pl[k + 1][1];
                double ex = bx - ax, ey = by - ay, l2 = ex * ex + ey * ey;
                if (l2 < 1e-6) continue;
                double u = Math.max(0, Math.min(1, ((px - ax) * ex + (py - ay) * ey) / l2));
                double d = Math.hypot(ax + u * ex - px, ay + u * ey - py);
                if (d < 8 && acuteAngle(dx, dy, ex, ey) < 30) return true;
            }
        }
        return false;
    }

    /** The first crossing at or after along, or null. */
    static double[] nextAfter(double[][] xs, double along) {
        for (double[] x : xs) if (x[0] >= along) return x;
        return null;
    }

    /** What to say before a crossing. */
    static String say(int kind) {
        if ((kind & SIGNALS) != 0)
            return L_t("前方红绿灯路口，看灯过马路", "Traffic lights ahead. Cross on the walk signal.");
        if ((kind & MAJOR) != 0)
            return L_t("前方过马路，注意来车", "Road crossing ahead. Watch for traffic.");
        return L_t("前方路口，注意来车", "Side street ahead. Watch for traffic.");
    }

    private static String L_t(String zh, String en) {
        return com.qixing.hud.common.L.t(zh, en);
    }
}
