package com.qixing.hud.phone;

import java.util.ArrayList;
import java.util.List;

/**
 * Running mode: walking routes first, road crossings found from map data, and the warnings a
 * runner hears before each crossing and turn.
 */
public final class RunModeTest {
    // A straight route due north from here, 600 m long.
    static final double LAT0 = 37.3300, LON0 = -121.8900;
    static final double KY = 111320.0, KX = 111320.0 * Math.cos(Math.toRadians(LAT0));

    public static void main(String[] args) {
        // The prompts checked here are the Chinese ones, whatever the machine's language.
        com.qixing.hud.common.L.en = false;
        // ---- route choice
        check("foot".equals(Router.serversFor(Router.RUN)[0][0]), "running asks for a walking route first");
        check("bike".equals(Router.serversFor(Router.RUN)[1][0]), "then a cycling route");
        check("bike".equals(Router.serversFor(Router.RIDE)[0][0]), "riding asks for a cycling route first");
        check("car".equals(Router.serversFor(Router.RUN)[2][0]), "car route only as the last resort");
        Route r = straight();
        r.profile = "foot";
        r.sport = Router.RUN;
        check(Router.savedHeader(r).equals("foot,run"), "saved route remembers the mode");
        check(Router.warning(r).isEmpty(), "walking route for a run: no warning");
        r.profile = "bike";
        check(Router.warning(r).contains("人行道"), "cycling route for a run warns about pavements");
        r.profile = "car";
        r.sport = Router.RIDE;
        check(Router.warning(r).contains("驾车"), "driving route for a ride still warns");

        // ---- crossings from map data
        r = straight();
        List<Crossings.Way> ways = new ArrayList<>();
        List<double[]> lights = new ArrayList<>();
        ways.add(road("residential", east(100), 0));          // a side street straight across
        ways.add(road("service", east(150), 0));              // a driveway: not a road to warn about
        ways.add(road("primary", east(200), 0));              // a main road, two carriageways
        ways.add(road("primary", east(212), 0));
        lights.add(ll(3, 205));
        ways.add(road("tertiary", east(260), 0));             // crossed at a slant
        ways.get(ways.size() - 1).lat[0] -= 30 / KY;
        Crossings.Way br = road("trunk", east(300), 0);       // a road bridge over the path
        br.layered = true;
        ways.add(br);
        Crossings.Way fb = new Crossings.Way();               // the path on a footbridge ...
        fb.highway = "footway";
        fb.layered = true;
        fb.lat = new double[]{LAT0 + 340 / KY, LAT0 + 365 / KY};
        fb.lon = new double[]{LON0, LON0};
        ways.add(fb);
        ways.add(road("primary", east(352), 0));              // ... over a main road
        ways.add(along(400, 480, 6));                         // a road beside the path: not crossed
        ways.add(road("residential", teeEast(520), 0));       // a T junction: the road ends at the path
        double[][] x = Crossings.find(r, ways, lights);
        List<String> got = new ArrayList<>();
        for (double[] c : x) got.add(Math.round(c[0]) + ":" + (int) c[1]);
        check(x.length == 4, "four crossings, got " + got);
        check(near(x[0], 100) && x[0][1] == 0, "side street at 100 m: " + got);
        check(near(x[1], 200) && x[1][1] == (Crossings.MAJOR | Crossings.SIGNALS),
                "main road with lights at 200 m, both carriageways as one: " + got);
        check(near(x[2], 245) && x[2][1] == Crossings.MAJOR, "slanted crossing at 245 m: " + got);
        check(near(x[3], 520), "T junction at 520 m: " + got);
        check(Crossings.acuteAngle(1, 0, -1, 0.01) < 1, "angle ignores direction");

        // ---- what a runner hears (3 m/s, one fix a second)
        r = straight();
        r.sport = Router.RUN;
        r.crossings = x;
        addTurn(r, 400, "left", "B 路");
        List<String> said = run(r, 3);
        int lights200 = indexOf(said, "前方红绿灯路口");
        check(lights200 >= 0, "lights warned: " + said);
        check(count(said, "前方路口，注意来车") == 2, "side street and T junction warned: " + said);
        check(count(said, "前方过马路，注意来车") == 1, "slanted main road warned: " + said);
        check(said.stream().noneMatch(s -> s.startsWith("前方250米")), "no 250 m prompt when running: " + said);
        check(said.stream().anyMatch(s -> s.matches("前方1[05]0米，左转.*")), "first turn prompt within 150 m: " + said);
        check(said.stream().anyMatch(s -> s.matches("前方[34]0米，左转.*")), "second turn prompt within 40 m: " + said);

        // A crossing at the turn is said with the turn, not on its own.
        r = straight();
        r.sport = Router.RUN;
        r.crossings = new double[][]{{405, Crossings.MAJOR, 0, 0}};
        addTurn(r, 400, "right", "");
        said = run(r, 3);
        check(said.stream().anyMatch(s -> s.contains("右转") && s.endsWith("，注意来车")), "turn prompt warns: " + said);
        check(count(said, "前方过马路") == 0, "no separate crossing prompt: " + said);

        // A crossing right after a turn prompt waits for it to finish, but is still said before.
        r = straight();
        r.sport = Router.RUN;
        r.crossings = new double[][]{{290, 0, 0, 0}};
        addTurn(r, 400, "left", "");
        said = run(r, 3);
        check(count(said, "前方路口") == 1, "crossing still said: " + said);
        check(said.get(0).startsWith("前方150米，左转") && said.get(1).startsWith("前方路口"),
                "turn prompt first, crossing after it: " + said);

        // Riding: no crossing prompts, the usual 250 m prompt.
        r = straight();
        r.crossings = x;
        addTurn(r, 400, "left", "");
        said = run(r, 5);
        check(count(said, "注意来车") == 0, "riding: no crossing prompts: " + said);
        check(said.stream().anyMatch(s -> s.startsWith("前方250米")), "riding keeps the 250 m prompt: " + said);

        System.out.println("RunModeTest passed");
    }

    private static Route straight() {
        Route r = new Route();
        r.id = 1;
        int n = 61;
        r.lat = new double[n];
        r.lon = new double[n];
        for (int i = 0; i < n; i++) {
            r.lat[i] = LAT0 + i * 10 / KY;
            r.lon[i] = LON0;
        }
        r.buildCum();
        Route.Step dep = new Route.Step();
        dep.type = "depart";
        r.steps.add(dep);
        Route.Step arr = new Route.Step();
        arr.type = "arrive";
        arr.along = r.totalDist;
        r.steps.add(arr);
        return r;
    }

    private static void addTurn(Route r, double at, String mod, String name) {
        Route.Step s = new Route.Step();
        s.type = "turn";
        s.modifier = mod;
        s.name = name;
        s.along = at;
        s.code = Instr.code(s.type, s.modifier);
        r.steps.add(r.steps.size() - 1, s);
    }

    /** Runs the route at spd m/s and returns what is said. */
    private static List<String> run(Route r, double spd) {
        Prompts p = new Prompts();
        List<String> said = new ArrayList<>();
        for (double along = 0; along < r.totalDist; along += spd) {
            int next = -1;
            for (int i = 1; i < r.steps.size(); i++) {
                if (r.steps.get(i).along > along + 3) {
                    next = i;
                    break;
                }
            }
            if (next < 0) break;
            String t = p.next(r, next, r.steps.get(next).along - along, spd, 0);
            if (t != null) said.add(t);
        }
        return said;
    }

    /** A road running east-west across the route at the given point list. */
    private static double[][] east(double at) {
        return new double[][]{ll(-60, at), ll(60, at)};
    }

    /** A road from 60 m east that ends at the route. */
    private static double[][] teeEast(double at) {
        return new double[][]{ll(60, at), ll(0, at)};
    }

    private static Crossings.Way along(double from, double to, double eastM) {
        Crossings.Way w = new Crossings.Way();
        w.highway = "secondary";
        w.lat = new double[]{LAT0 + from / KY, LAT0 + to / KY};
        w.lon = new double[]{LON0 + eastM / KX, LON0 + eastM / KX};
        return w;
    }

    private static Crossings.Way road(String hw, double[][] pts, int lanes) {
        Crossings.Way w = new Crossings.Way();
        w.highway = hw;
        w.lanes = lanes;
        w.lat = new double[pts.length];
        w.lon = new double[pts.length];
        for (int i = 0; i < pts.length; i++) {
            w.lat[i] = pts[i][0];
            w.lon[i] = pts[i][1];
        }
        return w;
    }

    /** {lat, lon} of a point eastM east of the route and northM along it. */
    private static double[] ll(double eastM, double northM) {
        return new double[]{LAT0 + northM / KY, LON0 + eastM / KX};
    }

    private static boolean near(double[] c, double at) {
        return Math.abs(c[0] - at) < 3;
    }

    private static int count(List<String> said, String part) {
        int n = 0;
        for (String s : said) if (s.contains(part)) n++;
        return n;
    }

    private static int indexOf(List<String> said, String part) {
        for (int i = 0; i < said.size(); i++) if (said.get(i).contains(part)) return i;
        return -1;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
