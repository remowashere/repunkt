package com.repunkt.ui;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.provider.Settings;
import android.view.View;
import android.view.animation.PathInterpolator;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared look and feel for repunkt's own apps: the keypad-menu style of the MP02.
 *
 * A black (or Punkt-green) screen; one focused row large near the top, the other rows small and
 * dimmed below it; an optional second line and a short right-aligned badge on the focused row; and a
 * small status line along the bottom. Sizes and colours match the device's native menu so our apps
 * feel at home on it.
 *
 * Original implementation. Licensed MIT with the rest of repunkt.
 */
public final class Ui {

    private Ui() { }

    // Colours. BG follows the device setting (green by default, true black if the user picked it);
    // the rest are fixed. Read with colours(Context) before drawing.
    public static int BG = 0xff000e00;
    public static final int FG = 0xffffffff, DIM = 0x81ffffff, FAINT = 0x40ffffff;

    // Name of the shared system setting that selects the background (0 = green, 1 = black).
    private static final String BG_SETTING = "mp02_farbe";

    // Layout metrics, in density-independent pixels, scaled by scale().
    public static final int HEAD = 84;                 // focused row sits this far below the top
    public static final int FOCUS_H = 56, FOCUS_T = 40, FOCUS_X = 5;   // focused row: height, text size, left inset
    public static final int ROW_H = 32, ROW_T = 24, ROW_X = 30;        // other rows: height, text size, left inset

    public static final Typeface FONT = Typeface.DEFAULT;

    static {
        try {
            Context c = (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (c != null) colours(c);
        } catch (Throwable ignored) { }
    }

    /** Re-read the background colour from the device setting. */
    public static void colours(Context c) {
        int v = 0;
        try { v = Settings.Global.getInt(c.getContentResolver(), BG_SETTING, 0); } catch (Exception ignored) { }
        BG = v == 1 ? 0xff000000 : 0xff000e00;
    }

    /** Font-scale factor from the system settings, clamped so the layout still holds. */
    public static float scale(Context c) {
        return Math.max(0.85f, Math.min(1.25f, c.getResources().getConfiguration().fontScale));
    }

    /** Paint the window background in the current colour (call after colours(), e.g. in onResume). */
    public static void window(Activity a) {
        colours(a);
        a.getWindow().getDecorView().setBackgroundColor(BG);
        a.getWindow().getDecorView().invalidate();
    }

    /** s shortened with a trailing ".." so it fits in width w when drawn with p. */
    public static String fit(Paint p, String s, float w) {
        if (s == null) return "";
        if (p.measureText(s) <= w) return s;
        int n = p.breakText(s, true, Math.max(0, w - p.measureText("..")), null);
        return s.substring(0, n) + "..";
    }

    /** One menu entry: a line of text, an optional second line shown only while focused, and a tag. */
    public static final class Item {
        public final String text, sub;
        public final Object tag;
        /** optional short value shown on the right of the row (e.g. a count); null = none */
        public String right;
        public Item(String text, String sub, Object tag) { this.text = text; this.sub = sub; this.tag = tag; }
        public Item(String text) { this(text, null, null); }
    }

    /**
     * The menu list. Draws only on change. Selection changes animate with a short slide.
     *
     * Public surface used by the apps: set(items, selected), selected(), current(), items(), size(),
     * the hint field and status(text).
     */
    public static class Rows extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<Item> items = new ArrayList<>();
        private final float k;
        private int sel;
        private float slide;          // 0 at rest; +1 arriving from below, -1 from above
        private ValueAnimator anim;

        /** Optional one-line key hint, shown along the bottom when set. */
        public String hint = "";
        /**
         * When true the focused row shows its right-hand value on the line below (white, right-aligned)
         * instead of beside the large text, so long names are not cut short. Other rows are unchanged.
         */
        public boolean rightBelow;
        private String message = "";  // transient status, shown for a while then fades
        private long messageAt;
        private static final long MESSAGE_MS = 4000;
        private final Runnable clear = this::invalidate;

        public Rows(Context c) {
            super(c);
            k = scale(c);
            colours(c);
            setFocusable(true);
            setDefaultFocusHighlightEnabled(false);
            p.setTypeface(FONT);
        }

        public void set(List<Item> list, int select) {
            items.clear();
            items.addAll(list);
            sel = Math.max(0, Math.min(select, items.size() - 1));
            invalidate();
        }

        public int selected() { return sel; }
        public int size() { return items.size(); }
        public Item current() { return sel >= 0 && sel < items.size() ? items.get(sel) : null; }
        public List<Item> items() { return new ArrayList<>(items); }

        /** Move the selection by d rows, with a slide; returns true if it actually moved. */
        public boolean move(int d) {
            if (items.isEmpty()) return false;
            int n = Math.max(0, Math.min(items.size() - 1, sel + d));
            if (n == sel) return false;
            sel = n;
            if (anim != null) anim.cancel();
            anim = ValueAnimator.ofFloat(d > 0 ? 1f : -1f, 0f);
            anim.setDuration(300);
            anim.setInterpolator(new PathInterpolator(0f, 0f, 0.2f, 1f));
            anim.addUpdateListener(a -> { slide = (float) a.getAnimatedValue(); invalidate(); });
            anim.start();
            return true;
        }

        /** Show a message along the bottom for a few seconds; if it ends with "…" it stays until replaced. */
        public void status(String s) {
            message = s == null ? "" : s;
            messageAt = android.os.SystemClock.uptimeMillis();
            removeCallbacks(clear);
            if (!message.isEmpty()) postDelayed(clear, MESSAGE_MS + 20);
            invalidate();
        }
        public String status() { return message; }

        /** Redraw so the bottom hint shows again (e.g. after a key press that did nothing). */
        public void nudgeHint() { invalidate(); }

        /** The bottom line to draw now: a fresh message takes priority, otherwise the hint; null = none. */
        private String bottomLine() {
            if (!message.isEmpty()) {
                if (message.endsWith("…")) return message;
                if (android.os.SystemClock.uptimeMillis() - messageAt < MESSAGE_MS) return message;
            }
            return hint == null || hint.isEmpty() ? null : hint;
        }

        /** Split s into at most two lines of width w; the second holds the whole remainder. */
        private String[] wrap(Paint q, String s, float w) {
            if (q.measureText(s) <= w) return new String[]{s};
            int n = Math.max(1, q.breakText(s, true, w, null));
            int space = s.lastIndexOf(' ', n);
            if (space > n / 3 && n < s.length()) n = space;
            return new String[]{s.substring(0, n).trim(), s.substring(n).trim()};
        }

        private int subLines(float w) {
            Item cur = current();
            if (cur == null || cur.sub == null || cur.sub.isEmpty()) return 0;
            if (rightBelow) return 1;
            Paint q = new Paint(p);
            q.setTextSize(ROW_T * 0.8f * k);
            return wrap(q, cur.sub, w - ROW_X - 6).length;
        }

        /** Draw it.right right-aligned at size/colour; returns the width it took (0 if none). */
        private float right(Canvas c, Item it, float w, float y, float size, int colour) {
            if (it.right == null || it.right.isEmpty()) return 0;
            p.setTextSize(size); p.setColor(colour);
            float b = p.measureText(it.right);
            c.drawText(it.right, w - 8 * k - b, y, p);
            return b + 14 * k;
        }

        private void sub(Canvas c, String s, float w, float y) {
            p.setTextSize(ROW_T * 0.8f * k); p.setColor(DIM);
            float b = w - ROW_X - 6;
            String[] z = wrap(p, s, b);
            c.drawText(z[0], ROW_X, y + 24 * k, p);
            if (z.length > 1) c.drawText(fit(p, z[1], b), ROW_X, y + 46 * k, p);
        }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(BG);
            float w = getWidth();
            float top = HEAD * k + slide * ROW_H * k;
            String bottom = bottomLine();
            boolean hasBottom = bottom != null;

            c.save();
            if (hasBottom) c.clipRect(0, 0, w, getHeight() - 22 * k);
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                float y;
                if (i == sel) {
                    y = top + FOCUS_H * k * 0.74f;
                    if (rightBelow) {
                        float rb = right(c, it, w, y + 24 * k, ROW_T * k, FG);
                        p.setTextSize(FOCUS_T * k); p.setColor(FG);
                        c.drawText(fit(p, it.text, w - FOCUS_X - 6), FOCUS_X, y, p);
                        if (it.sub != null && !it.sub.isEmpty()) { // one line, shortened, beside the value
                            p.setTextSize(ROW_T * 0.8f * k); p.setColor(DIM);
                            c.drawText(fit(p, it.sub, w - ROW_X - 6 - rb), ROW_X, y + 24 * k, p);
                        }
                        continue;
                    }
                    float rb = right(c, it, w, y, FOCUS_T * 0.8f * k, FG);
                    p.setTextSize(FOCUS_T * k); p.setColor(FG);
                    c.drawText(fit(p, it.text, w - FOCUS_X - 6 - rb), FOCUS_X, y, p);
                    if (it.sub != null && !it.sub.isEmpty()) sub(c, it.sub, w, y);
                    continue;
                }
                float subExtra = subLines(w) * 22 * k;
                if (i < sel) y = top - (sel - i) * ROW_H * k + ROW_H * k * 0.72f;
                else y = top + FOCUS_H * k + subExtra + (i - sel - 1) * ROW_H * k + ROW_H * k * 0.78f;
                if (y < -ROW_H || y > getHeight() + ROW_H) continue;
                if (y + 7 * k > getHeight() - (hasBottom ? 22 * k : 0)) continue;
                float rb = right(c, it, w, y, ROW_T * k, DIM);
                p.setTextSize(ROW_T * k); p.setColor(DIM);
                c.drawText(fit(p, it.text, w - ROW_X - 6 - rb), ROW_X, y, p);
            }
            c.restore();

            if (hasBottom) {
                p.setTextSize(14 * k); p.setColor(DIM);
                float hw = p.measureText(bottom);
                c.drawText(fit(p, bottom, w - 10), Math.max(5, (w - hw) / 2), getHeight() - 5 * k, p);
            }
        }
    }
}
