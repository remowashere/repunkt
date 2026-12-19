package com.repunkt.chat;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.animation.PathInterpolator;
import com.repunkt.ui.Ui;
import java.util.ArrayList;
import java.util.List;

/**
 * Conversation list in the MP02 menu style: menu rows with, on the right, a round counter for unread
 * messages and a "D" for a draft; under the selected row the date and last message. After the fixed
 * entries a divider line.
 */
final class Conversations extends View {
    static final class Row {
        final String text, sub; final int unread; final boolean draft; final Object tag;
        Row(String text, String sub, int unread, boolean draft, Object tag) { this.text = text; this.sub = sub; this.unread = unread; this.draft = draft; this.tag = tag; }
    }

    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    final List<Row> rows = new ArrayList<>();
    final float k;
    int sel, divider = -1;
    float shift;
    ValueAnimator anim;

    Conversations(Context c) { super(c); k = Ui.scale(c); setFocusable(true); setDefaultFocusHighlightEnabled(false); p.setTypeface(Ui.FONT); }

    void set(List<Row> l, int s, int divider) {
        rows.clear(); rows.addAll(l);
        this.divider = divider;
        sel = Math.max(0, Math.min(s, rows.size() - 1));
        invalidate();
    }

    Row current() { return sel < rows.size() ? rows.get(sel) : null; }

    boolean move(int d) {
        int n = Math.max(0, Math.min(rows.size() - 1, sel + d));
        if (n == sel) return false;
        sel = n;
        if (anim != null) anim.cancel();
        anim = ValueAnimator.ofFloat(d > 0 ? 1f : -1f, 0f);
        anim.setDuration(300);
        anim.setInterpolator(new PathInterpolator(0f, 0f, 0.2f, 1f));
        anim.addUpdateListener(a -> { shift = (float) a.getAnimatedValue(); invalidate(); });
        anim.start();
        return true;
    }

    /** Draw the right-hand marks (counter, D); returns the width they take up. */
    float badges(Canvas c, Row it, float yMid, float d, boolean focus) {
        float x = getWidth() - 7 * k, r = d / 2;
        p.setTextSize((focus ? 24 : 16) * k);
        if (it.draft) {
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.5f * k); p.setColor(focus ? Ui.FG : Ui.DIM);
            c.drawCircle(x - r, yMid, r - k, p);
            p.setStyle(Paint.Style.FILL);
            c.drawText("D", x - r - p.measureText("D") / 2, yMid + p.getTextSize() * 0.36f, p);
            x -= d + 7 * k;
        }
        if (it.unread > 0) {
            String n = it.unread > 99 ? "99" : String.valueOf(it.unread);
            p.setColor(focus ? Ui.FG : Ui.DIM);
            c.drawCircle(x - r, yMid, r, p);
            p.setColor(Ui.BG);
            c.drawText(n, x - r - p.measureText(n) / 2, yMid + p.getTextSize() * 0.36f, p);
            x -= d + 7 * k;
        }
        return getWidth() - x;
    }

    @Override protected void onDraw(Canvas c) {
        c.drawColor(Ui.BG);
        float w = getWidth(), top = Ui.HEAD * k + shift * Ui.ROW_H * k;
        Row cur = current();
        float subExtra = cur != null && cur.sub != null && !cur.sub.isEmpty() ? 22 * k : 0;
        for (int i = 0; i < rows.size(); i++) {
            Row it = rows.get(i);
            float y, right;
            if (i == sel) {
                y = top + Ui.FOCUS_H * k * 0.74f;
                right = badges(c, it, y - 14 * k, 32 * k, true);
                p.setTextSize(Ui.FOCUS_T * k); p.setColor(Ui.FG);
                c.drawText(Ui.fit(p, it.text, w - Ui.FOCUS_X - right - 6), Ui.FOCUS_X, y, p);
                if (subExtra > 0) {
                    p.setTextSize(Ui.ROW_T * 0.8f * k); p.setColor(Ui.DIM);
                    c.drawText(Ui.fit(p, it.sub, w - Ui.ROW_X - 6), Ui.ROW_X, y + 24 * k, p);
                }
            } else {
                if (i < sel) y = top - (sel - i) * Ui.ROW_H * k + Ui.ROW_H * k * 0.72f;
                else y = top + Ui.FOCUS_H * k + subExtra + (i - sel - 1) * Ui.ROW_H * k + Ui.ROW_H * k * 0.78f;
                if (y < -Ui.ROW_H * k || y - 7 * k > getHeight()) continue;
                right = badges(c, it, y - 8 * k, 24 * k, false);
                p.setTextSize(Ui.ROW_T * k); p.setColor(Ui.DIM);
                c.drawText(Ui.fit(p, it.text, w - Ui.ROW_X - right - 6), Ui.ROW_X, y, p);
            }
            if (i == divider && i != sel) { // thin line above the first conversation
                p.setColor(Ui.FAINT);
                float ly = (i < sel ? y - Ui.ROW_H * k * 0.72f : y - Ui.ROW_H * k * 0.78f) + 1;
                c.drawRect(Ui.ROW_X, ly, w - 7 * k, ly + 1, p);
            }
        }
    }
}
