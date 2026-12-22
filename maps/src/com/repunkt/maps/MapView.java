package com.repunkt.maps;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.location.Location;
import android.os.SystemClock;
import android.view.View;
import com.repunkt.ui.Ui;

/**
 * The map: OSM tiles centred on (lat, lon) at zoom z, the own position (dot + accuracy circle), the
 * target (ring) — or an arrow at the edge pointing to it when off screen — the attribution, and a
 * bottom line with distance and bearing to the target or the position accuracy.
 */
final class MapView extends View implements Tiles.Owner {
    static final int MIN_Z = 2, MAX_Z = 19;
    private static final long NOTE_MS = 4000;
    private static final int ME = 0xff2f80ed, TARGET = 0xffe0322b;

    final Tiles tiles;
    private final float k;
    double lat = 52.0, lon = 5.5;   // centre
    int z = 7;
    Location me;                    // latest own position; null = none yet
    boolean follow;                 // keep the map on me as I move
    Place target;
    String state = "";              // shown instead of the accuracy when there is no fix (e.g. "Location is off")
    private String note = "";
    private long noteAt;

    // Visible tile range, read from the tile threads (wanted()).
    private volatile int vz = -1, vx0, vx1, vy0, vy1;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmp = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect src = new Rect();
    private final RectF dst = new RectF();
    private final Path arrow = new Path();
    private final Runnable clearNote = this::invalidate;

    MapView(Context c) {
        super(c);
        k = Ui.scale(c);
        tiles = new Tiles(c, this);
        setFocusable(true);
        setDefaultFocusHighlightEnabled(false);
    }

    // ---------- moving ----------

    void centre(double la, double lo) { lat = Geo.clampLat(la); lon = lo; invalidate(); }

    /** Shift the view by a fraction of the screen (fx to the east, fy to the south). */
    void pan(float fx, float fy) {
        follow = false;
        double x = Geo.lonToX(lon, z) + fx * getWidth(), y = Geo.latToY(lat, z) + fy * getHeight();
        y = Math.max(0, Math.min(Geo.world(z), y));
        centre(Geo.yToLat(y, z), Geo.xToLon(x, z));
    }

    boolean zoom(int d) {
        int n = Math.max(MIN_Z, Math.min(MAX_Z, z + d));
        if (n == z) return false;
        z = n;
        invalidate();
        return true;
    }

    void setMe(Location l) {
        me = l;
        if (follow) centre(l.getLatitude(), l.getLongitude());
        else invalidate();
    }

    /** Show a short message in the bottom line for a few seconds. */
    void note(String s) {
        note = s == null ? "" : s;
        noteAt = SystemClock.uptimeMillis();
        removeCallbacks(clearNote);
        postDelayed(clearNote, NOTE_MS + 20);
        invalidate();
    }

    // ---------- tiles ----------

    @Override public boolean wanted(int tz, int tx, int ty) {
        if (tz != vz || ty < vy0 || ty > vy1) return false;
        int n = 1 << tz;
        for (int x = vx0; x <= vx1; x++) if (((x % n) + n) % n == tx) return true;
        return false;
    }

    @Override public void loaded() { invalidate(); }

    // ---------- drawing ----------

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawColor(Ui.BG);
        int n = 1 << z;
        double left = Geo.lonToX(lon, z) - w / 2.0, top = Geo.latToY(lat, z) - h / 2.0;
        int tx0 = (int) Math.floor(left / Geo.TILE), tx1 = (int) Math.floor((left + w - 1) / Geo.TILE);
        int ty0 = (int) Math.floor(top / Geo.TILE), ty1 = (int) Math.floor((top + h - 1) / Geo.TILE);
        vx0 = tx0; vx1 = tx1; vy0 = ty0; vy1 = ty1; vz = z;

        for (int ty = ty0; ty <= ty1; ty++) {
            if (ty < 0 || ty >= n) continue;
            for (int tx = tx0; tx <= tx1; tx++) {
                int x = ((tx % n) + n) % n;
                float dl = (float) (tx * (double) Geo.TILE - left), dt = (float) (ty * (double) Geo.TILE - top);
                Bitmap b = tiles.get(z, x, ty);
                if (b != null) c.drawBitmap(b, dl, dt, bmp);
                else if (!standIn(c, x, ty, dl, dt)) grid(c, dl, dt);
            }
        }

        if (me != null) drawMe(c, left, top);
        if (target != null) drawTarget(c, left, top, w, h);
        drawAttribution(c, w);
        drawBottom(c, w, h);
    }

    /** Draw a missing tile from a coarser tile that is still in memory, scaled up (blurry but useful). */
    private boolean standIn(Canvas c, int x, int y, float dl, float dt) {
        for (int d = 1; d <= 4 && z - d >= 0; d++) {
            Bitmap b = tiles.cached(z - d, x >> d, y >> d);
            if (b == null) continue;
            int size = Geo.TILE >> d, mask = (1 << d) - 1;
            int sx = (x & mask) * size, sy = (y & mask) * size;
            src.set(sx, sy, sx + size, sy + size);
            dst.set(dl, dt, dl + Geo.TILE, dt + Geo.TILE);
            c.drawBitmap(b, src, dst, bmp);
            return true;
        }
        return false;
    }

    /** A tile we have nothing for: a faint grid, so moving around still shows something. */
    private void grid(Canvas c, float dl, float dt) {
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1);
        p.setColor(Ui.FAINT);
        c.drawRect(dl + 0.5f, dt + 0.5f, dl + Geo.TILE - 0.5f, dt + Geo.TILE - 0.5f, p);
        p.setColor(0x18ffffff);
        for (int i = 1; i < 4; i++) {
            float o = i * Geo.TILE / 4f;
            c.drawLine(dl + o, dt, dl + o, dt + Geo.TILE, p);
            c.drawLine(dl, dt + o, dl + Geo.TILE, dt + o, p);
        }
        p.setStyle(Paint.Style.FILL);
    }

    private void drawMe(Canvas c, double left, double top) {
        float x = (float) (Geo.lonToX(me.getLongitude(), z) - left), y = (float) (Geo.latToY(me.getLatitude(), z) - top);
        if (me.hasAccuracy()) {
            float r = (float) (me.getAccuracy() / Geo.metresPerPixel(me.getLatitude(), z));
            if (r > 8 * k) {
                p.setStyle(Paint.Style.FILL); p.setColor(0x302f80ed);
                c.drawCircle(x, y, r, p);
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.5f * k); p.setColor(0x902f80ed);
                c.drawCircle(x, y, r, p);
            }
        }
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xffffffff); c.drawCircle(x, y, 7 * k, p);
        p.setColor(ME); c.drawCircle(x, y, 5 * k, p);
    }

    private void drawTarget(Canvas c, double left, double top, int w, int h) {
        float x = (float) (Geo.lonToX(target.lon, z) - left), y = (float) (Geo.latToY(target.lat, z) - top);
        float m = 10 * k, bottom = h - barHeight();
        if (x >= m && x <= w - m && y >= m && y <= bottom - m) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(5 * k); p.setColor(0xffffffff); c.drawCircle(x, y, 9 * k, p);
            p.setStrokeWidth(3 * k); p.setColor(TARGET); c.drawCircle(x, y, 9 * k, p);
            p.setStyle(Paint.Style.FILL); c.drawCircle(x, y, 2.5f * k, p);
            return;
        }
        // Off screen: an arrow on the edge, on the line from the centre towards the target.
        float cx = w / 2f, cy = bottom / 2f, dx = x - cx, dy = y - cy;
        float t = Math.min(dx == 0 ? Float.MAX_VALUE : (cx - m) / Math.abs(dx), dy == 0 ? Float.MAX_VALUE : (cy - m) / Math.abs(dy));
        float ax = cx + dx * t, ay = cy + dy * t;
        float s = 9 * k;
        arrow.reset();
        arrow.moveTo(s, 0); arrow.lineTo(-s * 0.7f, -s * 0.7f); arrow.lineTo(-s * 0.3f, 0); arrow.lineTo(-s * 0.7f, s * 0.7f); arrow.close();
        c.save();
        c.translate(ax, ay);
        c.rotate((float) Math.toDegrees(Math.atan2(dy, dx)));
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2 * k); p.setColor(0xffffffff); c.drawPath(arrow, p);
        p.setStyle(Paint.Style.FILL); p.setColor(TARGET); c.drawPath(arrow, p);
        c.restore();
    }

    private void drawAttribution(Canvas c, int w) {
        String s = getContext().getString(R.string.attribution);
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(10 * k);
        float tw = p.measureText(s), th = 13 * k;
        p.setColor(0xc0ffffff);
        c.drawRect(w - tw - 6 * k, 0, w, th, p);
        p.setColor(0xff333333);
        c.drawText(s, w - tw - 3 * k, th - 3 * k, p);
    }

    private float barHeight() { return 20 * k; }

    /** Bottom line: a fresh note, else distance and bearing to the target, else the own position state. */
    private void drawBottom(Canvas c, int w, int h) {
        String s;
        if (!note.isEmpty() && SystemClock.uptimeMillis() - noteAt < NOTE_MS) s = note;
        else s = info();
        float bh = barHeight();
        p.setStyle(Paint.Style.FILL);
        p.setColor((Ui.BG & 0x00ffffff) | 0xd8000000);
        c.drawRect(0, h - bh, w, h, p);
        p.setTextSize(14 * k);
        p.setColor(Ui.FG);
        String zl = "z" + z;
        float zw = p.measureText(zl);
        c.drawText(Ui.fit(p, s, w - zw - 18 * k), 5 * k, h - 5 * k, p);
        p.setColor(Ui.DIM);
        c.drawText(zl, w - zw - 5 * k, h - 5 * k, p);
    }

    String info() {
        Context ctx = getContext();
        if (target != null) {
            if (me == null) return target.name;
            float[] d = Geo.distance(me.getLatitude(), me.getLongitude(), target.lat, target.lon);
            return Geo.formatDistance(d[0]) + " " + Geo.compass(d[1]) + " · " + target.name;
        }
        if (me == null) return state.isEmpty() ? ctx.getString(R.string.no_fix) : state;
        String s = me.hasAccuracy() ? ctx.getString(R.string.accuracy, Geo.formatDistance(me.getAccuracy())) : me.getProvider();
        long age = (System.currentTimeMillis() - me.getTime()) / 60000;
        if (age >= 2) s += " · " + ctx.getString(R.string.ago, age);
        return s;
    }
}
