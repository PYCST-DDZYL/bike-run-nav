package com.qixing.hud.phone;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns close together: each must be announced in time to act on it. Rides a straight
 * synthetic route at cycling speed and records what would be spoken.
 */
public final class TurnChainTest {
    public static void main(String[] args) {
        // The prompts checked here are the Chinese ones, whatever the machine's language.
        com.qixing.hud.common.L.en = false;
        // Left, left again 20 m on, then right 20 m after that: one prompt names all three,
        // and none of the later two gets a prompt of its own (no time for one).
        List<String> said = ride(new double[]{300, 320, 340}, new String[]{"left", "left", "right"});
        check(said.contains("前方250米，左转，进入 A 路，紧接着左转，再右转"), "far prompt names the chain: " + said);
        check(said.size() > 1 && said.get(1).matches("前方[56]0米，左转，紧接着左转，再右转"), "near prompt names the chain: " + said);
        check(said.size() == 2, "no separate prompts inside the chain: " + said);

        // Left, then right 40 m later: the first prompts name both; after the first turn there
        // is time for a short reminder of the second, but not for its 250 m prompt.
        said = ride(new double[]{300, 340}, new String[]{"left", "right"});
        check(said.get(0).endsWith("，随后右转"), "far prompt says then-right: " + said);
        check(said.get(1).endsWith("，随后右转"), "near prompt says then-right: " + said);
        check(said.size() == 3 && said.get(2).startsWith("前方") && said.get(2).contains("右转"),
                "short reminder after the first turn: " + said);

        // Turns 150 m apart are independent: two prompts each, none mentions the other.
        said = ride(new double[]{300, 450}, new String[]{"left", "right"});
        check(said.size() == 4, "independent turns get their own prompts: " + said);
        for (String s : said) check(!s.contains("随后") && !s.contains("紧接着"), "no then: " + s);

        // A roundabout: its own exit step is part of it. "环岛第3出口" is not followed by
        // "随后驶出环岛"; a real turn right after the exit is still named.
        said = ride(new double[]{300, 330, 345}, new String[]{"", "right", "right"},
                new String[]{"roundabout", "exit roundabout", "turn"});
        check(said.get(0).startsWith("前方250米，环岛第3出口") && said.get(0).endsWith("，随后右转"),
                "roundabout then right: " + said);
        for (String s : said) check(!s.contains("随后驶出") && !s.contains("紧接着驶出"), "exit not a then: " + s);

        System.out.println("TurnChainTest passed");
    }

    private static List<String> ride(double[] at, String[] mods) {
        String[] types = new String[at.length];
        java.util.Arrays.fill(types, "turn");
        return ride(at, mods, types);
    }

    private static List<String> ride(double[] at, String[] mods, String[] types) {
        Route r = new Route();
        r.id = 1;
        Route.Step dep = new Route.Step();
        dep.type = "depart";
        r.steps.add(dep);
        for (int i = 0; i < at.length; i++) {
            Route.Step s = new Route.Step();
            s.type = types[i];
            s.modifier = mods[i];
            if (s.type.equals("roundabout")) s.exit = 3;
            s.name = i == 0 ? "A 路" : "";
            s.along = at[i];
            s.code = Instr.code(s.type, s.modifier);
            r.steps.add(s);
        }
        Route.Step arr = new Route.Step();
        arr.type = "arrive";
        arr.along = 1000;
        r.steps.add(arr);

        Prompts p = new Prompts();
        List<String> said = new ArrayList<>();
        for (double along = 0; along < 1000; along += 5) { // 5 m/s, one fix a second
            int next = -1;
            for (int i = 1; i < r.steps.size(); i++) {
                if (r.steps.get(i).along > along + 3) {
                    next = i;
                    break;
                }
            }
            if (next < 0 || "arrive".equals(r.steps.get(next).type)) continue;
            String t = p.next(r, next, r.steps.get(next).along - along, 5, 0);
            if (t != null) said.add(t);
        }
        return said;
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
