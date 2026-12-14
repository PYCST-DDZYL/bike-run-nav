package com.qixing.hud.phone;

import com.qixing.hud.common.L;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Decides what to say before each turn. Pure Java so it can be tested on a computer with real
 * routes and simulated GPS.
 * <ul>
 * <li>"前方250米，左转，进入 X" between 260 and 90 m, "前方50米，左转" between 60 and 8 m.</li>
 * <li>Distances are counted to the moment the rider hears the prompt: the fix is already a little
 * old, and making the speech and playing it (on the glasses) takes about a second. Without this,
 * on a real route the rider was a median 10 m closer to the turn than the prompt said.</li>
 * </ul>
 */
final class Prompts {
    /** Seconds from a fix to the rider hearing the prompt, beyond the fix's own age. */
    static double SPEAK_LAG = 1.0;

    private final Set<String> spoken = new HashSet<>();
    /** Calls since the last prompt. */
    private int quiet = 99;

    void clear() {
        spoken.clear();
        quiet = 99;
    }

    /**
     * @param nextIdx index of the next real maneuver in r.steps
     * @param mdist   distance to it along the route, metres (from the shown position)
     * @param spd     ground speed, m/s
     * @param fixAge  age of the fix, seconds
     * @return what to say now, or null
     */
    String next(Route r, int nextIdx, double mdist, double spd, double fixAge) {
        Route.Step next = r.steps.get(nextIdx);
        String key = r.id + ":" + nextIdx;
        String act = Instr.action(next);
        String road = Instr.road(next);
        boolean arrive = "arrive".equals(next.type);
        String say = act + (arrive ? "" : (road.isEmpty() ? "" : L.t("，", " ") + road));
        // Turns right after this one would otherwise be announced too late to act on
        // ("前方10米…"): name them now, the way car navigation says "随后右转". A chain of
        // turns (left, left again, then right at once) is named in full, up to three turns.
        String then = "";
        int[] chain = new int[2];
        int nChain = 0;
        double prev = next.along;
        for (int i = nextIdx + 1; i < r.steps.size() && nChain < chain.length; i++) {
            Route.Step s = r.steps.get(i);
            if (s.silent && !"arrive".equals(s.type)) continue;
            if (Instr.isRoundaboutExit(next, s)) continue; // "第3出口" already says where to leave
            double gap = s.along - prev;
            if (gap >= THEN_GAP) break;
            String word = nChain > 0 ? L.t("，再", ", then ")
                    : gap < IMMEDIATE_GAP ? L.t("，紧接着", ", then immediately ") : L.t("，随后", ", then ");
            then += word + lc(Instr.action(s));
            chain[nChain++] = i;
            prev = s.along;
        }
        // Where the rider will be when the prompt is heard.
        double lead = Math.max(0, spd) * (Math.min(3, Math.max(0, fixAge)) + SPEAK_LAG);
        double d = mdist - lead;
        String out = null;
        // A runner covers 250 m in well over a minute: the first prompt that early is forgotten
        // by the turn, so running prompts come closer in.
        boolean run = r.run();
        double farMax = run ? RUN_FAR : 260, farMin = run ? 70 : 90, nearMax = run ? RUN_NEAR : 60;
        double along = next.along - mdist;
        if (d <= farMax && d > farMin && spoken.add(key + ":far")) {
            out = ahead(d) + lc(say) + then;
        } else if (d <= nearMax && mdist > 8 && spoken.add(key + ":near")) {
            // (the lower bound on the distance itself: the lead must never skip this prompt)
            spoken.add(key + ":far");
            // The street name helps pick the right one of two close side streets; left out when
            // a chain of turns follows, so the prompt stays short enough to finish in time.
            String name = then.isEmpty() && !arrive && !road.isEmpty() ? L.t("，", " ") + road : "";
            out = ahead(Math.max(0, d)) + lc(act) + name + then;
            // A road crossed at this turn: said with the turn, not as a second prompt after it.
            if (run && !arrive) {
                for (double[] x : r.crossings) {
                    if (x[0] < next.along - 30) continue;
                    if (x[0] > next.along + 25) break;
                    if (spoken.add(r.id + ":x:" + Math.round(x[0]))) out += L.t("，注意来车", ". Watch for traffic.");
                }
            }
        }
        // A new prompt cuts off the one playing: a crossing warning waits until the last prompt
        // has had time to finish (calls come once per fix, about a second apart).
        if (out == null && run && quiet >= 4) out = crossing(r, along, lead);
        quiet = out == null ? quiet + 1 : 0;
        if (spoken.contains(key + ":near")) {
            // Already announced as "随后…": no separate far prompt for those turns. A turn far
            // enough after its predecessor still gets its own short "前方30米，右转" once the
            // first turn is done; one that follows at once (no time to say anything) does not.
            prev = next.along;
            for (int k = 0; k < nChain; k++) {
                Route.Step s = r.steps.get(chain[k]);
                spoken.add(r.id + ":" + chain[k] + ":far");
                if (s.along - prev < IMMEDIATE_GAP) spoken.add(r.id + ":" + chain[k] + ":near");
                prev = s.along;
            }
        }
        return out;
    }

    /** Running: the first prompt within this many metres, the second within RUN_NEAR. */
    static final double RUN_FAR = 150, RUN_NEAR = 40;
    /** Running: a road crossing is announced this many metres before it. */
    static final double CROSS_AHEAD = 40;

    /**
     * The warning for the next road crossing on a running route, once, about 40 m before it
     * (counted to when the runner hears it). One already behind the runner is never announced.
     */
    String crossing(Route r, double along, double lead) {
        for (double[] x : r.crossings) {
            double d = x[0] - along - lead;
            if (d < -3) continue;
            if (d > CROSS_AHEAD) return null;
            if (spoken.add(r.id + ":x:" + Math.round(x[0]))) return Crossings.say((int) x[1]);
        }
        return null;
    }

    /** A turn closer than this after the previous one is announced together with it. */
    static final double THEN_GAP = 50;
    /** Closer than this there is no time for a prompt of its own between the two turns. */
    static final double IMMEDIATE_GAP = 25;

    /** "前方250米，" / "In 250 meters, ". */
    static String ahead(double m) {
        return L.en ? "In " + roundSay(m) + ", " : "前方" + roundSay(m) + "，";
    }

    /** English reads better mid-sentence in lower case ("In 50 meters, turn left"). */
    static String lc(String s) {
        if (!L.en || s.isEmpty()) return s;
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    static String roundSay(double m) {
        if (m >= 1000) return String.format(Locale.US, "%.1f", m / 1000) + L.t("公里", " kilometers");
        long v = m >= 100 ? Math.round(m / 50.0) * 50 : Math.max(10, Math.round(m / 10.0) * 10);
        return v + L.t("米", " meters");
    }
}
