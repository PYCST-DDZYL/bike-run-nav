package com.qixing.hud.phone;

/** Hardware-free checks for delayed Android location callbacks. */
public final class FixTimingTest {
    public static void main(String[] args) {
        long now = 60_000_000_000L;
        long age8Seconds = now - 8_000_000_000L;
        if (!FixTiming.recent(age8Seconds, now, FixTiming.LIVE_MAX_MS))
            throw new AssertionError("an 8-second fix is usable");
        if (FixTiming.recent(age8Seconds, now, FixTiming.GPS_GOOD_MAX_MS))
            throw new AssertionError("a delayed GPS callback cannot suppress newer network fixes");
        long age20Seconds = now - 20_000_000_000L;
        if (FixTiming.recent(age20Seconds, now, FixTiming.LIVE_MAX_MS))
            throw new AssertionError("old fixes cannot trigger turns, rerouting or arrival");
        if (!FixTiming.recent(age20Seconds, now, FixTiming.START_MAX_MS))
            throw new AssertionError("a recently cached position can still start a route");
        if (FixTiming.recent(now + 1, now, FixTiming.START_MAX_MS)
                || FixTiming.recent(0, now, FixTiming.START_MAX_MS))
            throw new AssertionError("unset or future timestamps are not usable");
        System.out.println("FixTimingTest OK");
    }
}
