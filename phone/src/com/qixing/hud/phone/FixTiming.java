package com.qixing.hud.phone;

/** Age checks for Android location timestamps measured on the monotonic clock. */
final class FixTiming {
    static final long LIVE_MAX_MS = 10_000;
    static final long START_MAX_MS = 30_000;
    static final long GPS_GOOD_MAX_MS = 5_000;

    private FixTiming() {}

    static boolean recent(long fixNs, long nowNs, long limitMs) {
        return fixNs > 0 && fixNs <= nowNs && nowNs - fixNs < limitMs * 1_000_000L;
    }
}
