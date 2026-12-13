package com.qixing.hud.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * The next turn as a big arrow, drawn the same way as on the glasses so the phone and the HUD
 * look alike. Codes: left, right, slight-/sharp-left/right, uturn, roundabout, arrive, else straight.
 */
final class TurnArrow extends View {
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private String code = "";
    private int exit;

    TurnArrow(Context c, int color) {
        super(c);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(color);
        fill.setColor(color);
        txt.setColor(color);
        txt.setTypeface(Typeface.DEFAULT_BOLD);
    }

    void set(String code, int exit) {
        code = code == null ? "" : code;
        if (code.equals(this.code) && exit == this.exit) return;
        this.code = code;
        this.exit = exit;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        // Drawn in a 160 x 160 box, scaled to the view.
        float s = Math.min(getWidth(), getHeight()) / 160f;
        c.save();
        c.translate((getWidth() - 160 * s) / 2, (getHeight() - 160 * s) / 2);
        c.scale(s, s);
        draw160(c);
        c.restore();
    }

    private void draw160(Canvas c) {
        RectF r = new RectF(0, 0, 160, 160);
        float cx = r.centerX(), bottom = r.bottom - 6, len = r.height() * 0.40f, sw = r.width() * 0.13f;
        stroke.setStrokeWidth(sw);
        path.reset();
        switch (code) {
            case "arrive": {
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
                    txt.setTextSize(rr * 1.1f);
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
        float ex = (float) (ox + len * Math.sin(ar));
        float ey = (float) (mid - len * Math.cos(ar));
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
}
