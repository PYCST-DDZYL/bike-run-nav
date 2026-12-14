package com.qixing.hud.glasses;

import android.content.Context;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

import com.qixing.hud.common.Geo;
import com.qixing.hud.common.L;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 480x640 monochrome-green HUD: turn arrow, distance, road, heading-up route map, speed/ETA. */
final class HudView extends View {
    private static final int G = Color.rgb(0, 255, 80);
    private static final int GD = Color.rgb(0, 120, 40);
    private static final int GDD = Color.rgb(0, 60, 20);

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final double[] xy = new double[2];
    private final SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private boolean zoomIn;
    private boolean moving;
    private final Runnable tick = this::invalidate;

    HudView(Context c) {
        super(c);
        setBackgroundColor(Color.BLACK);
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        txt.setColor(G);
    }

    /** A mode picked by swiping but not confirmed yet ("ride"/"run"), and since when. */
    private String pendingSport;
    private long pendingAt;
    static final long PENDING_MS = 10000;

    private String shownSport(HudState s) {
        if (pendingSport != null && System.currentTimeMillis() - pendingAt < PENDING_MS) return pendingSport;
        pendingSport = null;
        return "run".equals(s.sport) ? "run" : "ride";
    }

    /** A swipe: the other mode, waiting for a tap. */
    void swipeSport() {
        HudService svc = HudService.I;
        if (svc == null) return;
        HudState s = svc.st.snap();
        pendingSport = "run".equals(shownSport(s)) ? "ride" : "run";
        pendingAt = System.currentTimeMillis();
        invalidate();
    }

    /** A tap: the picked mode, or null when nothing is waiting to be confirmed. */
    String confirmSport() {
        String p = pendingSport != null && System.currentTimeMillis() - pendingAt < PENDING_MS ? pendingSport : null;
        pendingSport = null;
        invalidate();
        return p;
    }

    void toggleZoom() {
        zoomIn = !zoomIn;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float sx = getWidth() / 480f, sy = getHeight() / 640f;
        moving = false;
        int sc = c.save();
        try {
            c.scale(sx, sy);
            HudService svc = HudService.I;
            if (svc == null) {
                drawCentered(c, L.t("正在启动…", "Starting…"), 320, 36, G, true);
            } else {
                // Copy under the lock, draw without it, so drawing never blocks the receiver thread.
                HudState s = svc.st.snap();
                // The phone reports once a second; at 25 km/h that is 7 m between reports. Carry
                // the last report forward along the heading so the display tracks the rider
                // instead of trailing behind. The next report corrects any drift.
                moving = s.connected && s.nav && !s.arr && s.gps && s.spd > 1;
                if (moving) {
                    double dt = Math.min(1.2, Math.max(0, (System.currentTimeMillis() - s.stateAt) / 1000.0));
                    double d = s.spd * dt, b = Math.toRadians(s.brg);
                    s.lat += d * Math.cos(b) / 111320.0;
                    s.lon += d * Math.sin(b) / (111320.0 * Math.cos(Math.toRadians(s.lat)));
                    s.mdist = Math.max(0, s.mdist - d);
                    if (s.xd >= 0) s.xd -= d;
                    s.rem = Math.max(0, s.rem - d);
                }
                // A dropped link usually comes back within seconds (the watchdog redials at once).
                // Keep the last turn on screen meanwhile instead of blanking it; only a long outage
                // falls back to the waiting screen. Nothing is extrapolated while the link is down.
                // Counted from the last navigation report, so a link that keeps opening and dying
                // without sending anything cannot keep an old turn up for ever.
                boolean holding = !s.connected && s.nav && !s.arr && s.stateAt > 0
                        && System.currentTimeMillis() - s.stateAt < HOLD_MS;
                if (!(s.nav && !s.arr && !s.sim)) svc.wantHead(false); // sensor off outside a ride
                if (holding) drawNav(c, s);
                else if (!s.connected) drawWaiting(c, svc.localIp);
                else if (s.nav && s.arr) drawArrived(c, s);
                else if (s.nav) drawNav(c, s);
                else drawIdle(c, s);
            }
        } catch (Throwable t) {
            // Never let one bad frame close the HUD; the next frame gets fresh data.
            android.util.Log.w("QixingHud", "draw: " + t);
        } finally {
            c.restoreToCount(sc);
        }
        // Smooth motion while riding (10 frames a second); a slow tick otherwise to save power.
        // Exactly one pending tick: every draw (also those triggered by phone data) would otherwise
        // add another timer chain, and after a few minutes the view would redraw flat out.
        removeCallbacks(tick);
        postDelayed(tick, moving ? 100 : 1000);
    }

    // ------------------------------------------------------------------ screens

    private void drawWaiting(Canvas c, String ip) {
        drawCentered(c, L.t("骑行/跑步", "Bike/Run"), 120, 50, G, true);
        drawCentered(c, L.t("等待连接手机", "Waiting for the phone"), 190, 34, G, false);
        float y = 270;
        String[] lines = {
                L.t("1. 手机打开「骑行/跑步」", "1. Open Bike/Run on the phone"),
                L.t("2. 手机开热点，眼镜连上热点", "2. Join the phone's hotspot"),
                L.t("   或手机打开蓝牙（已配对即可）", "   or turn on phone Bluetooth"),
        };
        for (String l : lines) {
            drawLeft(c, l, 30, y, 26, GD, false);
            y += 42;
        }
        y += 20;
        drawLeft(c, L.t("手机端下载：", "Get the phone app:"), 30, y, 24, GD, false);
        y += 38;
        if (ip != null && !ip.isEmpty()) {
            drawLeft(c, L.t("浏览器打开", "open in a browser"), 30, y, 24, GD, false);
            y += 40;
            drawLeft(c, "http://" + ip + ":47802", 30, y, 28, G, true);
        } else {
            drawLeft(c, L.t("眼镜先连上 Wi-Fi 或热点后显示地址", "Join Wi-Fi first to see the address"), 30, y, 22, GD, false);
        }
        drawClock(c);
    }

    /** Connected, no ride: only the corners; the screen stays free for the map once a ride starts. */
    private void drawIdle(Canvas c, HudState s) {
        drawStatus(c, s);
        // The mode: two boxes, the current one filled. A swiped-to mode is outlined and blinks
        // "点一下确认" until a tap confirms it (or 10 s pass).
        String cur = "run".equals(s.sport) ? "run" : "ride";
        String shown = shownSport(s);
        boolean pending = !shown.equals(cur);
        drawModeBox(c, new RectF(40, 150, 230, 230), L.t("骑行", "Cycling"), "ride".equals(shown), pending);
        drawModeBox(c, new RectF(250, 150, 440, 230), L.t("跑步", "Running"), "run".equals(shown), pending);
        if (pending) {
            drawCentered(c, L.t("点一下镜框确认", "Tap the frame to confirm"), 280, 28, G, true);
            postInvalidateDelayed(500);
        } else {
            drawCentered(c, L.t("左右滑动镜框可切换", "Swipe on the frame to switch"), 280, 20, GDD, false);
        }
        float cx = 240, cy = 400;
        drawMe(c, cx, cy, GD);
        drawCentered(c, L.t("在手机上选目的地", "Pick a destination on the phone"), cy + 70, 20, GDD, false);
        drawCorners(c, s, false);
    }

    private void drawModeBox(Canvas c, RectF r, String label, boolean on, boolean pending) {
        if (on && !pending) {
            fill.setColor(G);
            c.drawRoundRect(r, 14, 14, fill);
            drawCenteredAt(c, label, r.centerX(), r.centerY() + 13, 36, Color.BLACK, true);
            return;
        }
        stroke.setColor(on ? G : GDD);
        stroke.setStrokeWidth(on ? 5 : 2);
        boolean blinkOff = on && (System.currentTimeMillis() / 500) % 2 == 1;
        if (!blinkOff) c.drawRoundRect(r, 14, 14, stroke);
        drawCenteredAt(c, label, r.centerX(), r.centerY() + 13, 36, on ? G : GD, on);
    }

    private void drawArrived(Canvas c, HudState s) {
        drawStatus(c, s);
        drawManeuver(c, "arrive", 0, new RectF(160, 90, 320, 250));
        drawCentered(c, L.t("已到达目的地", "You have arrived"), 340, 44, G, true);
        String d = s.dest.isEmpty() ? s.routeDest : s.dest;
        drawCentered(c, ellipsize(d, 440, 30), 400, 30, GD, false);
    }

    /** How long the last turn stays on screen after the phone link drops. */
    static final long HOLD_MS = 30000;

    private void drawNav(Canvas c, HudState s) {
        // Which way the head faces, relative to the map's up (the way the route goes). Not in a
        // simulation: the glasses do not move then, so there is nothing to show.
        meAngle = 0;
        HudService svc = HudService.I;
        if (svc != null) {
            boolean want = s.nav && !s.arr && !s.sim;
            svc.wantHead(want);
            if (want) {
                svc.head.onCourse(s.brg, s.spd, s.connected && s.gps, SystemClock.elapsedRealtime());
                meAngle = svc.head.arrow(s.brg);
                svc.headState(svc.head.ready());
                if (svc.head.ready()) moving = true; // follow the head smoothly, standing too
            }
        }
        if (SystemClock.elapsedRealtime() < testUntil) meAngle = testAngle;
        // The map is the screen; everything else is small and sits on top of it.
        drawMap(c, s, new RectF(0, 0, 480, 640));

        // Next turn: a compact card in the top-left corner. Running, the head bobs with every
        // step and small type blurs: a bigger arrow and distance.
        boolean run = "run".equals(s.sport);
        float cardH = run ? 140 : 104, dy = run ? 8 : 0;
        fill.setColor(Color.BLACK);
        c.drawRect(0, 0, 480, cardH, fill);
        c.save();
        c.translate(8, run ? 22 : 30);
        float as = run ? 0.62f : 0.45f;
        c.scale(as, as);
        drawManeuver(c, s.man, s.exit, new RectF(0, 0, 160, 160));
        c.restore();
        String[] du = distParts(s.mdist);
        txt.setTypeface(Typeface.DEFAULT_BOLD);
        txt.setTextSize(run ? 66 : 46);
        txt.setColor(G);
        float x = run ? 120 : 90;
        float base = run ? 90 : 72;
        c.drawText(du[0], x, base, txt);
        float w = txt.measureText(du[0]);
        txt.setTypeface(Typeface.DEFAULT);
        txt.setTextSize(run ? 30 : 24);
        c.drawText(du[1], x + w + 6, base, txt);
        String act = s.mdist > 2000 && "straight".equals(s.man) ? L.t("沿当前道路直行", "Continue straight") : s.act;
        String line = s.road.isEmpty() ? act : act + " · " + s.road;
        boolean then = thenClose(s);
        float ts = run ? 25 : 22;
        drawLeft(c, ellipsize(line, (then ? 290 : 380) - (x - 90), ts), x, run ? 128 : 98, ts, G, false);
        if (then) {
            // The turn right after this one, the way car navigation shows "then ↱": a rider
            // who knows a second turn is coming can line up for it before the first.
            fill.setColor(GDD);
            c.drawRoundRect(new RectF(388, 26 + dy, 476, 102 + dy), 10, 10, fill);
            txt.setTypeface(Typeface.DEFAULT_BOLD);
            txt.setTextSize(17);
            txt.setColor(G);
            String tw = s.gap < 25 ? L.t("紧接着", "then") : L.t("随后", "then");
            c.drawText(tw, 432 - txt.measureText(tw) / 2, 46 + dy, txt);
            c.save();
            c.translate(408, 50 + dy);
            c.scale(0.3f, 0.3f);
            drawManeuver(c, s.man2, s.exit2, new RectF(0, 0, 160, 160));
            c.restore();
        }
        fill.setColor(GDD);
        c.drawRect(0, cardH, 480, cardH + 2, fill);

        // A road to cross just ahead (running): a bright bar right under the card, the one thing
        // on screen that is not about the route, so it is not missed.
        float y = cardH + 4;
        if (s.xd >= 0 && s.xd <= 45 && !s.arr) {
            fill.setColor(G);
            c.drawRect(0, y, 480, y + 44, fill);
            String xt = (s.xk & 2) != 0 ? L.t("⚠ 红绿灯 · 看灯过马路", "⚠ Lights · cross on walk signal")
                    : (s.xk & 1) != 0 ? L.t("⚠ 过马路 · 注意来车", "⚠ Road crossing · watch traffic")
                    : L.t("⚠ 路口 · 注意来车", "⚠ Side street · watch traffic");
            drawCentered(c, ellipsize(xt, 460, 28), y + 33, 28, Color.BLACK, true);
            y += 46;
        }

        // Message (rerouting etc.) just under the card.
        if (!s.msg.isEmpty()) {
            fill.setColor(Color.BLACK);
            c.drawRect(0, y, 480, y + 38, fill);
            drawCentered(c, ellipsize(s.msg, 460, 24), y + 28, 24, G, true);
        } else if (!s.connected) {
            // The link dropped: the turn shown is the last one received. Say so plainly.
            fill.setColor(Color.BLACK);
            c.drawRect(0, y, 480, y + 38, fill);
            drawCentered(c, L.t("与手机断开 · 正在重连…", "Phone link lost · reconnecting…"), y + 28, 24, G, true);
        }

        drawStatus(c, s);
        drawCorners(c, s, true);
    }

    /** Bottom corners: speed on the left; distance left, time left and arrival time on the right. */
    private void drawCorners(Canvas c, HudState s, boolean ride) {
        fill.setColor(Color.BLACK);
        c.drawRect(0, 606, 480, 640, fill);
        txt.setTypeface(Typeface.DEFAULT_BOLD);
        txt.setTextSize(24);
        txt.setColor(G);
        String spd = s.connected && s.hasPos ? String.valueOf(Math.round(s.spd * 3.6)) : "--";
        c.drawText(spd, 10, 632, txt);
        float sw = txt.measureText(spd);
        txt.setTypeface(Typeface.DEFAULT);
        txt.setTextSize(16);
        txt.setColor(GD);
        c.drawText("km/h", 10 + sw + 4, 632, txt);
        if (!ride) return;
        StringBuilder r = new StringBuilder(Geo.fmtDist(s.rem).replace(" ", ""));
        if (s.eta > 0) {
            long min = Math.max(0, Math.round((s.eta - System.currentTimeMillis()) / 60000.0));
            r.append(" · ").append(min >= 60 ? min / 60 + L.t("小时", "h") + (min % 60) + L.t("分", "m") : min + L.t("分钟", " min"));
            r.append(" · ").append(L.en ? hm.format(new Date(s.eta)) : hm.format(new Date(s.eta)) + "到");
        }
        txt.setTextSize(20);
        txt.setColor(G);
        String t = r.toString();
        c.drawText(t, 470 - txt.measureText(t), 631, txt);
    }

    // ------------------------------------------------------------------ parts

    /** Top corners: link state on the left (small), clock on the right. */
    private void drawStatus(Canvas c, HudState s) {
        txt.setTypeface(Typeface.DEFAULT);
        txt.setTextSize(16);
        String left;
        if (!s.connected) {
            // Bright, so the rider knows the turn shown is the last one received.
            txt.setColor(G);
            left = L.t("○ 重连中…", "○ Reconnecting…");
        } else {
            txt.setColor(GD);
            String k = "bt".equals(s.kind) ? L.t("蓝牙", "BT") : L.t("热点", "Wi-Fi");
            left = "● " + k + (s.sim ? L.t(" · 模拟", " · sim") : "") + (s.gps ? "" : L.t(" · GPS弱", " · weak GPS"));
        }
        fill.setColor(Color.BLACK);
        c.drawText(left, 8, 20, txt);
        txt.setColor(GD);
        String t = hm.format(new Date());
        c.drawText(t, 472 - txt.measureText(t), 20, txt);
    }

    private void drawClock(Canvas c) {
        txt.setTypeface(Typeface.DEFAULT);
        txt.setTextSize(22);
        txt.setColor(GD);
        String t = hm.format(new Date());
        c.drawText(t, 466 - txt.measureText(t), 30, txt);
    }

    // ------------------------------------------------------------------ map
    //
    // The map is drawn on a flat "ground" in top-down pixels (me at ME_GX/ME_GY, heading up), then
    // tilted with one perspective matrix, like the 3D view of a car or bike navigator: roads get
    // narrower and closer together towards the horizon, so it reads as the road in front of you.
    // Everything is a handful of vector strokes per frame; no tiles, no bitmaps, no extra memory.

    private static final float ME_GX = 240, ME_GY = 540;
    /** Head direction for the position arrow, degrees from the map's up (negative: left). */
    private double meAngle;
    /** Test hook (HudActivity): a fixed arrow angle until testUntil. */
    static volatile double testAngle;
    static volatile long testUntil;
    /** Route ahead (a road-like band), dimmer than the turn arrow so the arrow stands out. */
    private static final int RT = Color.rgb(0, 150, 50);
    private static final float ROAD_W = 26;
    private final Matrix persp = new Matrix();
    private final float[] pt = new float[2];
    private final double[] ll = new double[2];
    private final Path ahead = new Path(), arrow = new Path(), chev = new Path();
    private final PathMeasure pm = new PathMeasure();
    private final float[] pos = new float[2], tan = new float[2];
    private double gcb, gsb, gmpp, glat, glon;

    {
        // Ground rectangle -> trapezoid. Far edge (1100 px ahead of me) sits just under the
        // top card; the near edge is wider than the screen. Points behind the vanishing line
        // (ground y > ~980) would flip, so nothing is drawn further than 880 behind (see below).
        persp.setPolyToPoly(new float[]{0, -560, 480, -560, 480, 640, 0, 640}, 0,
                new float[]{150, 150, 330, 150, 640, 700, -160, 700}, 0, 4);
    }

    private void ground(double la, double lo, float[] out) {
        Geo.toXY(glat, glon, la, lo, xy);
        out[0] = (float) (ME_GX + (xy[0] * gcb - xy[1] * gsb) / gmpp);
        out[1] = (float) (ME_GY - (xy[0] * gsb + xy[1] * gcb) / gmpp);
    }

    private void drawMap(Canvas c, HudState s, RectF area) {
        int n = s.rlat.length;
        if (n < 2) return;
        boolean fresh = s.srid == s.rid; // a new route can arrive a moment before the matching state
        c.save();
        c.clipRect(area);
        // A fixed scale (about 400 m to the horizon): the junction then comes towards me at
        // exactly my riding speed, which is what makes the picture feel like the road ahead.
        // A scale that followed the distance would hold the junction still until the last metres.
        gmpp = zoomIn ? 0.25 : 0.4;
        double b = Math.toRadians(s.brg);
        gcb = Math.cos(b);
        gsb = Math.sin(b);
        glat = s.lat;
        glon = s.lon;
        int split = fresh ? Math.max(0, Math.min(n - 1, s.seg + 1)) : 0;
        // Every announced maneuver gets the arrow, "keep straight" at a fork included: that is
        // exactly where a rider is unsure which branch is meant.
        boolean turn = fresh && s.mdist < 450 && s.man != null && !s.man.isEmpty()
                && !"arrive".equals(s.man) && !"depart".equals(s.man);
        // How far past the turn the arrow reaches: through a following turn when one comes right
        // after (the arrow then shows the whole "left, then right" path), round a roundabout to
        // its exit, otherwise a short way and never into the next maneuver.
        // (a roundabout's own exit step also carries the roundabout icon, but has no exit
        // number and no rlen: its arrow ends a short way past the exit like any turn)
        boolean round = "roundabout".equals(s.man) && (s.rlen >= 0 || s.exit > 0);
        double after;
        if (thenClose(s)) after = s.gap + 20;
        else if (round) after = s.rlen >= 0 ? s.rlen + 15 : s.gap > 0 ? Math.min(90, Math.max(24, s.gap - 5)) : 60;
        else after = s.gap > 0 ? Math.min(24, Math.max(8, s.gap - 5)) : 24;

        c.save();
        c.concat(persp);
        stroke.setStrokeCap(Paint.Cap.ROUND);

        // 1. The roads at the turn: dim road bands from one centre point, so a crossroads looks
        //    like a crossroads; also the side streets just before it and the junction of a turn
        //    that follows at once. Nothing else: the rest of the map stays empty.
        if (turn && s.mdist < 250) drawJunctions(c, s, split);
        if (round && fresh && s.mdist < 250 && s.rlen > 5) drawRoundabout(c, s, split);

        // 2. Where I came from: a short dim band (the last 50 m). Only a short stretch: ground
        //    far behind me lies past the tilt's vanishing line and would be drawn mirrored.
        if (fresh && split > 0) {
            int first = split - 1;
            while (first > 0 && split - first < 40
                    && Geo.dist(s.lat, s.lon, s.rlat[first - 1], s.rlon[first - 1]) < 50) first--;
            path.reset();
            boolean started = false;
            for (int i = first; i < split; i++) {
                if (Geo.dist(s.lat, s.lon, s.rlat[i], s.rlon[i]) > 60) continue;
                ground(s.rlat[i], s.rlon[i], pt);
                if (!started) path.moveTo(pt[0], pt[1]); else path.lineTo(pt[0], pt[1]);
                started = true;
            }
            if (started) {
                path.lineTo(ME_GX, ME_GY);
                stroke.setColor(GDD);
                stroke.setStrokeWidth(ROAD_W);
                c.drawPath(path, stroke);
            }
        }

        // 3. The road ahead: a band up to a little past the next turn, with chevrons showing
        //    the direction of travel (the way Google Maps / Amap mark a route).
        double limit = fresh ? s.mdist + Math.max(80, after + 40) : 1500;
        if (routeAhead(s, split, 0, limit, ahead)) {
            stroke.setColor(RT);
            stroke.setStrokeWidth(ROAD_W);
            c.drawPath(ahead, stroke);
            drawChevrons(c, ahead, turn ? (float) ((s.mdist - 40) / gmpp) : Float.MAX_VALUE,
                    turn ? (float) ((s.mdist + after + 10) / gmpp) : -1);
        }

        // 3b. Road crossings ahead (running): zebra stripes across the route.
        if (fresh && s.xd >= 0 && s.xd < 200) drawCrossing(c, s, split, s.xd);

        // 4. The turn itself: a bright arrow laid on the road through the junction.
        if (turn && routeAhead(s, split, Math.max(0, s.mdist - 32), s.mdist + after, arrow)) {
            stroke.setStrokeCap(Paint.Cap.BUTT);
            stroke.setColor(Color.BLACK);
            stroke.setStrokeWidth(24);
            c.drawPath(arrow, stroke);
            pm.setPath(arrow, false);
            float len = pm.getLength();
            if (len > 1) {
                pm.getPosTan(len, pos, tan);
                arrowHead(c, pos[0], pos[1], tan[0], tan[1], 26, Color.BLACK);
                stroke.setColor(G);
                stroke.setStrokeWidth(13);
                c.drawPath(arrow, stroke);
                arrowHead(c, pos[0], pos[1], tan[0], tan[1], 19, G);
            }
            stroke.setStrokeCap(Paint.Cap.ROUND);
        }

        // 5. Destination: a ring at the end of the route once it is on screen.
        if (fresh && "arrive".equals(s.man) && s.mdist < 600) {
            ground(s.rlat[n - 1], s.rlon[n - 1], pt);
            stroke.setColor(G);
            stroke.setStrokeWidth(8);
            c.drawCircle(pt[0], pt[1], 22, stroke);
            fill.setColor(G);
            c.drawCircle(pt[0], pt[1], 9, fill);
        }
        c.restore();

        // Me: drawn flat on the screen where the tilted ground puts my position, pointing where
        // the head faces. The direction is taken on the ground and then through the same tilt as
        // the roads, so looking down a side street lays the arrow along that street on the map.
        pt[0] = ME_GX;
        pt[1] = ME_GY;
        persp.mapPoints(pt);
        float mx = pt[0], my = pt[1];
        float screenDeg = 0;
        if (meAngle != 0) {
            double a = Math.toRadians(meAngle);
            pt[0] = (float) (ME_GX + 80 * Math.sin(a));
            pt[1] = (float) (ME_GY - 80 * Math.cos(a));
            persp.mapPoints(pt);
            screenDeg = (float) Math.toDegrees(Math.atan2(pt[0] - mx, my - pt[1]));
        }
        c.save();
        c.rotate(screenDeg, mx, my);
        drawMe(c, mx, my, G);
        c.restore();
        c.restore();
    }

    private final double[] xa = new double[2], xb = new double[2];
    private final float[] xp = new float[2], xq = new float[2];

    /** Zebra stripes across the route at dist metres ahead: a road crossing. */
    private void drawCrossing(Canvas c, HudState s, int split, double dist) {
        if (!routePoint(s, split, Math.max(0, dist - 4), xa) || !routePoint(s, split, dist + 4, xb)) return;
        ground(xa[0], xa[1], xp);
        ground(xb[0], xb[1], xq);
        float dx = xq[0] - xp[0], dy = xq[1] - xp[1];
        float len = (float) Math.hypot(dx, dy);
        if (len < 1) return;
        dx /= len;
        dy /= len;
        float cx = (xp[0] + xq[0]) / 2, cy = (xp[1] + xq[1]) / 2;
        float px = -dy, py = dx; // across the route
        stroke.setStrokeCap(Paint.Cap.BUTT);
        stroke.setColor(Color.BLACK);
        stroke.setStrokeWidth(26);
        c.drawLine(cx - px * 34, cy - py * 34, cx + px * 34, cy + py * 34, stroke);
        stroke.setColor(G);
        stroke.setStrokeWidth(5);
        for (int k = -3; k <= 3; k++) {
            float ox = cx + px * k * 10, oy = cy + py * k * 10;
            c.drawLine(ox - dx * 10, oy - dy * 10, ox + dx * 10, oy + dy * 10, stroke);
        }
        stroke.setStrokeCap(Paint.Cap.ROUND);
    }

    /** Route ahead of me between d0 and d1 metres along the route, as a ground-pixel path. */
    private boolean routeAhead(HudState s, int split, double d0, double d1, Path out) {
        out.reset();
        double pl = s.lat, po = s.lon, d = 0;
        boolean started = false;
        for (int i = split; i < s.rlat.length && d <= d1; i++) {
            double nl = s.rlat[i], no = s.rlon[i];
            double seg = Geo.dist(pl, po, nl, no);
            if (seg > 0.01) {
                if (d + seg >= d0) {
                    double t0 = Math.max(0, (d0 - d) / seg), t1 = Math.min(1, (d1 - d) / seg);
                    if (!started) {
                        ground(pl + (nl - pl) * t0, po + (no - po) * t0, pt);
                        out.moveTo(pt[0], pt[1]);
                        started = true;
                    }
                    ground(pl + (nl - pl) * t1, po + (no - po) * t1, pt);
                    if (pt[1] > 800) break; // looped back far behind me: past the tilt's vanishing line
                    out.lineTo(pt[0], pt[1]);
                }
                d += seg;
            }
            pl = nl;
            po = no;
        }
        return started;
    }

    /** The point dist metres ahead along the route, into ll; false past the end. */
    private boolean routePoint(HudState s, int split, double dist, double[] out) {
        double pl = s.lat, po = s.lon, d = 0;
        for (int i = split; i < s.rlat.length; i++) {
            double nl = s.rlat[i], no = s.rlon[i];
            double seg = Geo.dist(pl, po, nl, no);
            if (seg > 0.01 && d + seg >= dist) {
                double t = Math.max(0, (dist - d) / seg);
                out[0] = pl + (nl - pl) * t;
                out[1] = po + (no - po) * t;
                return true;
            }
            d += seg;
            pl = nl;
            po = no;
        }
        return false;
    }

    /** A turn that follows the next one closely enough to be announced with it. */
    private static boolean thenClose(HudState s) {
        return !s.arr && s.gap >= 0 && s.gap < 50 && s.man2 != null && !s.man2.isEmpty();
    }

    private void drawJunctions(Canvas c, HudState s, int split) {
        stroke.setColor(GDD);
        stroke.setStrokeWidth(ROAD_W);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        float len = (float) Math.min(260, 70 / gmpp);
        // The turn itself.
        junctionAt(c, s, split, s.mlat, s.mlon, s.mdist, 20, len);
        // A turn right after it (left, then right at once): its roads too.
        if (thenClose(s)) {
            int k = stepAt(s, s.along + s.mdist);
            if (k >= 0 && k + 1 < s.slat.length) {
                junctionAt(c, s, split, s.slat[k + 1], s.slon[k + 1], s.mdist + s.gap, 20, len);
            }
        }
        // Side streets up to 60 m before the turn, shorter: with them on screen "the second
        // street on the left" can be told from the first, which a voice prompt alone cannot do.
        double[] cl = new double[8];
        int nc = 0;
        for (int i = 0; i < s.xlat.length && nc < cl.length; i += 1) {
            double dm = Geo.dist(s.mlat, s.mlon, s.xlat[i], s.xlon[i]);
            if (dm <= 20 || dm > 60) continue;
            if (Geo.dist(s.lat, s.lon, s.xlat[i], s.xlon[i]) >= s.mdist) continue; // beyond the turn
            boolean seen = false;
            for (int k = 0; k < nc; k += 2) {
                if (Geo.dist(cl[k], cl[k + 1], s.xlat[i], s.xlon[i]) < 12) seen = true;
            }
            if (seen) continue;
            cl[nc++] = s.xlat[i];
            cl[nc++] = s.xlon[i];
            junctionAt(c, s, split, s.xlat[i], s.xlon[i], s.mdist - dm, 12, len * 0.6f);
        }
    }

    /**
     * The roundabout as a ring, so the rider sees a roundabout and not a bend in the road:
     * the circle through its entry, the middle of the ridden arc, and its exit. A first exit
     * barely bends the route; then no believable circle exists and none is drawn.
     */
    private void drawRoundabout(Canvas c, HudState s, int split) {
        float[] p = new float[6];
        double[] d = {s.mdist, s.mdist + s.rlen / 2, s.mdist + s.rlen};
        for (int k = 0; k < 3; k++) {
            if (!routePoint(s, split, d[k], ll)) return;
            ground(ll[0], ll[1], pt);
            p[2 * k] = pt[0];
            p[2 * k + 1] = pt[1];
        }
        double ax = p[0], ay = p[1], bx = p[2], by = p[3], cx = p[4], cy = p[5];
        double den = 2 * (ax * (by - cy) + bx * (cy - ay) + cx * (ay - by));
        if (Math.abs(den) < 1e-6) return;
        double a2 = ax * ax + ay * ay, b2 = bx * bx + by * by, c2 = cx * cx + cy * cy;
        double ux = (a2 * (by - cy) + b2 * (cy - ay) + c2 * (ay - by)) / den;
        double uy = (a2 * (cx - bx) + b2 * (ax - cx) + c2 * (bx - ax)) / den;
        double rad = Math.hypot(ax - ux, ay - uy);
        if (rad * gmpp > 35 || rad * gmpp < 4) return;
        stroke.setColor(GDD);
        stroke.setStrokeWidth(ROAD_W);
        c.drawCircle((float) ux, (float) uy, (float) rad, stroke);
    }

    /** Index of the step nearest the given distance along the route, or -1. */
    private static int stepAt(HudState s, double along) {
        int best = -1;
        double bd = 30;
        for (int i = 0; i < s.salong.length; i++) {
            double d = Math.abs(s.salong[i] - along);
            if (d < bd) {
                bd = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * The roads of one junction that the route does not use, as dim bands from the route at
     * dAhead metres ahead. Side roads recorded within radius of (jla, jlo) belong to it.
     */
    private void junctionAt(Canvas c, HudState s, int split, double jla, double jlo, double dAhead,
                            double radius, float len) {
        if (dAhead < 0) return;
        if (!routePoint(s, split, Math.max(0, dAhead - 15), ll)) return;
        double bla = ll[0], blo = ll[1];
        if (!routePoint(s, split, dAhead, ll)) return;
        double cla = ll[0], clo = ll[1];
        if (!routePoint(s, split, dAhead + 15, ll)) return;
        double inB = Geo.bearing(bla, blo, cla, clo);
        double outB = Geo.bearing(cla, clo, ll[0], ll[1]);
        ground(cla, clo, pt);
        float jx = pt[0], jy = pt[1];
        double[] drawn = new double[8];
        int nd = 0;
        double head = Math.atan2(gsb, gcb);
        for (int i = 0; i < s.xlat.length && nd < drawn.length; i++) {
            if (Geo.dist(jla, jlo, s.xlat[i], s.xlon[i]) > radius) continue;
            double br = s.xbrg[i];
            // Skip the road I arrive on and the road I leave on (the route draws those), and
            // twins of a road already drawn (dual carriageways, a junction split in two).
            if (angDiff(br, inB + 180) < 35 || angDiff(br, outB) < 35) continue;
            boolean twin = false;
            for (int k = 0; k < nd; k++) if (angDiff(br, drawn[k]) < 30) twin = true;
            if (twin) continue;
            drawn[nd++] = br;
            double rel = Math.toRadians(br) - head;
            c.drawLine(jx, jy, jx + (float) (len * Math.sin(rel)), jy - (float) (len * Math.cos(rel)), stroke);
        }
    }

    private static double angDiff(double a, double b) {
        double d = Math.abs(((a - b) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }

    /** Small chevrons cut into the route band every so often, skipping [skipFrom, skipTo]. */
    private void drawChevrons(Canvas c, Path p, float skipFrom, float skipTo) {
        pm.setPath(p, false);
        float len = pm.getLength();
        stroke.setColor(Color.BLACK);
        stroke.setStrokeWidth(5);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        for (float d = 70; d < len - 20; d += 90) {
            if (d > skipFrom - 20 && d < skipTo + 20) continue;
            pm.getPosTan(d, pos, tan);
            float ux = tan[0], uy = tan[1], vx = -uy, vy = ux; // along, across
            chev.reset();
            chev.moveTo(pos[0] - ux * 5 + vx * 8, pos[1] - uy * 5 + vy * 8);
            chev.lineTo(pos[0] + ux * 5, pos[1] + uy * 5);
            chev.lineTo(pos[0] - ux * 5 - vx * 8, pos[1] - uy * 5 - vy * 8);
            c.drawPath(chev, stroke);
        }
    }

    private void arrowHead(Canvas c, float x, float y, float ux, float uy, float size, int color) {
        float vx = -uy, vy = ux;
        chev.reset();
        chev.moveTo(x + ux * size * 1.1f, y + uy * size * 1.1f);
        chev.lineTo(x + vx * size, y + vy * size);
        chev.lineTo(x - vx * size, y - vy * size);
        chev.close();
        fill.setColor(color);
        c.drawPath(chev, fill);
    }

    /** My position: an arrowhead pointing the way I ride (the map turns with me). */
    private void drawMe(Canvas c, float cx, float cy, int color) {
        path.reset();
        path.moveTo(cx, cy - 22);
        path.lineTo(cx + 15, cy + 14);
        path.lineTo(cx, cy + 6);
        path.lineTo(cx - 15, cy + 14);
        path.close();
        stroke.setColor(Color.BLACK);
        stroke.setStrokeWidth(8);
        c.drawPath(path, stroke);
        fill.setColor(color);
        c.drawPath(path, fill);
    }

    /** Big turn arrow inside r. */
    private void drawManeuver(Canvas c, String code, int exit, RectF r) {
        stroke.setColor(G);
        fill.setColor(G);
        float cx = r.centerX();
        float bottom = r.bottom - 6;
        float L = r.height() * 0.40f;
        float sw = r.width() * 0.13f;
        stroke.setStrokeWidth(sw);
        path.reset();
        if (code == null) code = "";
        switch (code) {
            case "arrive": {
                // flag
                float px = cx - 30;
                stroke.setStrokeWidth(sw * 0.6f);
                c.drawLine(px, r.top + 10, px, bottom, stroke);
                path.moveTo(px, r.top + 12);
                path.lineTo(px + 80, r.top + 40);
                path.lineTo(px, r.top + 70);
                path.close();
                c.drawPath(path, fill);
                return;
            }
            case "uturn": {
                float rx = cx + 22, lx = cx - 30, top = r.top + 30;
                path.moveTo(rx, bottom);
                path.lineTo(rx, top + 26);
                path.arcTo(new RectF(lx, top, rx, top + 52), 0, -180, false);
                path.lineTo(lx, r.centerY() + 10);
                c.drawPath(path, stroke);
                head(c, lx, r.centerY() + 10, 180, sw * 1.7f);
                return;
            }
            case "roundabout": {
                float rr = r.width() * 0.2f, ccy = r.top + rr + 22;
                stroke.setStrokeWidth(sw * 0.7f);
                c.drawCircle(cx, ccy, rr, stroke);
                stroke.setStrokeWidth(sw);
                c.drawLine(cx, bottom, cx, ccy + rr, stroke);
                float ex = cx + rr * 0.7f, ey = ccy - rr * 0.7f;
                c.drawLine(ex, ey, ex + 26, ey - 26, stroke);
                head(c, ex + 26, ey - 26, 45, sw * 1.6f);
                if (exit > 0) {
                    txt.setTypeface(Typeface.DEFAULT_BOLD);
                    txt.setTextSize(rr * 1.1f);
                    txt.setColor(G);
                    String e = String.valueOf(exit);
                    c.drawText(e, cx - txt.measureText(e) / 2, ccy + rr * 0.4f, txt);
                }
                return;
            }
            default:
                break;
        }
        float a;
        switch (code) {
            case "left": a = -90; break;
            case "right": a = 90; break;
            case "sharp-left": a = -135; break;
            case "sharp-right": a = 135; break;
            case "slight-left": a = -42; break;
            case "slight-right": a = 42; break;
            default: a = 0; break;
        }
        float ox = cx - a / 90f * 26f;
        float mid = r.top + r.height() * 0.52f;
        double ar = Math.toRadians(a);
        float ex = (float) (ox + L * Math.sin(ar));
        float ey = (float) (mid - L * Math.cos(ar));
        if (a == 0) ey = r.top + 34;
        path.moveTo(ox, bottom);
        path.lineTo(ox, mid);
        path.lineTo(ex, ey);
        c.drawPath(path, stroke);
        head(c, ex, ey, a, sw * 1.8f);
    }

    /** Filled arrow head with its tip beyond (x,y) in direction a (degrees, 0 = up). */
    private void head(Canvas c, float x, float y, float a, float size) {
        double ar = Math.toRadians(a);
        float dx = (float) Math.sin(ar), dy = (float) -Math.cos(ar);
        float px = -dy, py = dx;
        Path p = new Path();
        p.moveTo(x + dx * size, y + dy * size);
        p.lineTo(x + px * size, y + py * size);
        p.lineTo(x - px * size, y - py * size);
        p.close();
        c.drawPath(p, fill);
    }

    private String[] distParts(double m) {
        if (m < 1000) {
            long v = m < 100 ? Math.round(m) : Math.round(m / 10.0) * 10;
            return new String[]{String.valueOf(v), L.t("米", "m")};
        }
        return new String[]{String.format(Locale.US, m < 10000 ? "%.1f" : "%.0f", m / 1000.0), L.t("公里", "km")};
    }

    /** The largest of the given bold sizes at which s fits maxW (the last one if none does). */
    private float fitSize(String s, float maxW, float... sizes) {
        txt.setTypeface(Typeface.DEFAULT_BOLD);
        for (float z : sizes) {
            txt.setTextSize(z);
            if (s == null || txt.measureText(s) <= maxW) return z;
        }
        return sizes[sizes.length - 1];
    }

    private String ellipsize(String s, float maxW, float size) {
        if (s == null) return "";
        txt.setTextSize(size);
        if (s.length() > 200) s = s.substring(0, 200);
        if (txt.measureText(s) <= maxW) return s;
        String e = "…";
        // One pass (breakText), not a char-by-char loop: long text must never stall the UI thread.
        int n = txt.breakText(s, true, Math.max(0, maxW - txt.measureText(e)), null);
        if (n > 0 && n < s.length() && Character.isHighSurrogate(s.charAt(n - 1))) n--;
        return s.substring(0, Math.max(0, n)) + e;
    }

    private void drawCentered(Canvas c, String s, float y, float size, int color, boolean bold) {
        drawCenteredAt(c, s, 240, y, size, color, bold);
    }

    private void drawCenteredAt(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
        txt.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        txt.setTextSize(size);
        txt.setColor(color);
        c.drawText(s, x - txt.measureText(s) / 2, y, txt);
    }

    private void drawLeft(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
        txt.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        txt.setTextSize(size);
        txt.setColor(color);
        c.drawText(s, x, y, txt);
    }
}
