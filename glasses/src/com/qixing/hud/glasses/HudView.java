package com.qixing.hud.glasses;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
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
                    s.rem = Math.max(0, s.rem - d);
                }
                // A dropped link usually comes back within seconds (the watchdog redials at once).
                // Keep the last turn on screen meanwhile instead of blanking it; only a long outage
                // falls back to the waiting screen. Nothing is extrapolated while the link is down.
                // Counted from the last navigation report, so a link that keeps opening and dying
                // without sending anything cannot keep an old turn up for ever.
                boolean holding = !s.connected && s.nav && !s.arr && s.stateAt > 0
                        && System.currentTimeMillis() - s.stateAt < HOLD_MS;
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
        drawCentered(c, L.t("骑行导航", "Bike Nav HUD"), 120, 50, G, true);
        drawCentered(c, L.t("等待连接手机", "Waiting for the phone"), 190, 34, G, false);
        float y = 270;
        String[] lines = {
                L.t("1. 手机打开「骑行导航」", "1. Open Bike Nav on the phone"),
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
        float cx = 240, cy = 330;
        drawMe(c, cx, cy, GD);
        drawCentered(c, L.t("在手机上选目的地", "Pick a destination on the phone"), cy + 70, 20, GDD, false);
        drawCorners(c, s, false);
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
        // The map is the screen; everything else is small and sits on top of it.
        drawMap(c, s, new RectF(0, 0, 480, 640));

        // Next turn: a compact card in the top-left corner.
        fill.setColor(Color.BLACK);
        c.drawRect(0, 0, 480, 104, fill);
        c.save();
        c.translate(8, 30);
        c.scale(0.45f, 0.45f);
        drawManeuver(c, s.man, s.exit, new RectF(0, 0, 160, 160));
        c.restore();
        String[] du = distParts(s.mdist);
        txt.setTypeface(Typeface.DEFAULT_BOLD);
        txt.setTextSize(46);
        txt.setColor(G);
        float x = 90;
        c.drawText(du[0], x, 72, txt);
        float w = txt.measureText(du[0]);
        txt.setTypeface(Typeface.DEFAULT);
        txt.setTextSize(24);
        c.drawText(du[1], x + w + 6, 72, txt);
        String act = s.mdist > 2000 && "straight".equals(s.man) ? L.t("沿当前道路直行", "Continue straight") : s.act;
        String line = s.road.isEmpty() ? act : act + " · " + s.road;
        drawLeft(c, ellipsize(line, 380, 22), x, 98, 22, G, false);
        fill.setColor(GDD);
        c.drawRect(0, 104, 480, 106, fill);

        // Message (rerouting etc.) just under the card.
        if (!s.msg.isEmpty()) {
            fill.setColor(Color.BLACK);
            c.drawRect(0, 108, 480, 146, fill);
            drawCentered(c, ellipsize(s.msg, 460, 24), 136, 24, G, true);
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

    private void drawMap(Canvas c, HudState s, RectF area) {
        int n = s.rlat.length;
        if (n < 2) return;
        boolean fresh = s.srid == s.rid; // a new route can arrive a moment before the matching state
        c.save();
        c.clipRect(area);
        float cx = area.centerX(), cy = area.top + area.height() * 0.74f;
        // Zoom in as the turn gets close, so the junction fills the view when it matters.
        double mpp = zoomIn ? 0.45 : s.mdist < 150 ? 0.45 : s.mdist < 300 ? 0.8 : 1.6; // metres per pixel
        double b = Math.toRadians(s.brg);
        double cb = Math.cos(b), sb = Math.sin(b);
        double maxR = Math.max(area.width(), area.height()) * mpp * 1.3;

        // Only the next junction is drawn, and only once it is close: its other roads as thin dim
        // stubs, so a crossroads reads as a crossroads and the bright branch is the one to take.
        // Every other junction stays off the screen.
        boolean nearTurn = fresh && s.mdist < 200;
        if (nearTurn) {
            stroke.setColor(GD);
            stroke.setStrokeWidth(4);
            double stub = 80 * mpp; // about 80 px on screen
            for (int i = 0; i < s.xlat.length; i++) {
                if (Geo.dist(s.mlat, s.mlon, s.xlat[i], s.xlon[i]) > 25) continue;
                Geo.toXY(s.lat, s.lon, s.xlat[i], s.xlon[i], xy);
                double br = Math.toRadians(s.xbrg[i]);
                double ex = xy[0] + stub * Math.sin(br), ey = xy[1] + stub * Math.cos(br);
                c.drawLine((float) (cx + (xy[0] * cb - xy[1] * sb) / mpp), (float) (cy - (xy[0] * sb + xy[1] * cb) / mpp),
                        (float) (cx + (ex * cb - ey * sb) / mpp), (float) (cy - (ex * sb + ey * cb) / mpp), stroke);
            }
        }

        // The route: dim behind me; ahead only up to a short way past the next turn, so the line
        // shows which branch to take without the rest of the ride cluttering the view.
        int split = fresh ? Math.max(0, Math.min(n - 1, s.seg + 1)) : 0;
        int end = n;
        if (fresh) {
            double d = Geo.dist(s.lat, s.lon, s.rlat[split], s.rlon[split]);
            double limit = s.mdist + 70 * mpp + 20;
            for (int i = split + 1; i < n; i++) {
                if (d > limit) {
                    end = i;
                    break;
                }
                d += Geo.dist(s.rlat[i - 1], s.rlon[i - 1], s.rlat[i], s.rlon[i]);
            }
        }
        drawPolyline(c, s, Math.max(0, split - 40), split, s.lat, s.lon, cx, cy, mpp, cb, sb, maxR, GDD, 6, -1, cx, cy);
        drawPolyline(c, s, split, end, s.lat, s.lon, cx, cy, mpp, cb, sb, maxR, G, 8, 1, cx, cy);

        // The next turn: one small dot.
        if (fresh && s.mdist < 1500) {
            Geo.toXY(s.lat, s.lon, s.mlat, s.mlon, xy);
            fill.setColor(G);
            c.drawCircle((float) (cx + (xy[0] * cb - xy[1] * sb) / mpp), (float) (cy - (xy[0] * sb + xy[1] * cb) / mpp), 7, fill);
        }

        drawMe(c, cx, cy, G);

        c.restore();
    }

    /** joinMe: 1 = start the line at my position, -1 = end it at my position, 0 = neither. */
    private void drawPolyline(Canvas c, HudState s, int from, int to, double la0, double lo0, float cx, float cy,
                              double mpp, double cb, double sb, double maxR, int color, float width,
                              int joinMe, float mx, float my) {
        path.reset();
        boolean started = false;
        if (joinMe == 1) {
            path.moveTo(mx, my);
            started = true;
        }
        for (int i = from; i < to; i++) {
            Geo.toXY(la0, lo0, s.rlat[i], s.rlon[i], xy);
            double r = Math.hypot(xy[0], xy[1]);
            if (r > maxR * 3) {
                started = false;
                continue;
            }
            float px = (float) (cx + (xy[0] * cb - xy[1] * sb) / mpp);
            float py = (float) (cy - (xy[0] * sb + xy[1] * cb) / mpp);
            if (!started) {
                path.moveTo(px, py);
                started = true;
            } else {
                path.lineTo(px, py);
            }
        }
        if (joinMe == -1 && started) path.lineTo(mx, my);
        stroke.setColor(color);
        stroke.setStrokeWidth(width);
        c.drawPath(path, stroke);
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
        txt.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        txt.setTextSize(size);
        txt.setColor(color);
        c.drawText(s, 240 - txt.measureText(s) / 2, y, txt);
    }

    private void drawLeft(Canvas c, String s, float x, float y, float size, int color, boolean bold) {
        txt.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        txt.setTextSize(size);
        txt.setColor(color);
        c.drawText(s, x, y, txt);
    }
}
