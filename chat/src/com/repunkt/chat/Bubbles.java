package com.repunkt.chat;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import com.repunkt.ui.Ui;
import java.util.ArrayList;
import java.util.List;

/**
 * One conversation as speech bubbles (received on the left, sent on the right, date 16 px above,
 * bubble at most width − 87 px). Up/down selects message by message; a bubble that does not fit on
 * screen is read page by page (2 lines stay visible). Redraws only on changes.
 */
final class Bubbles extends View {
    static final class Bubble {
        final long id; final String text, head; final boolean mine; final int type;
        final List<String> lines = new ArrayList<>();
        float y, h; // position in the content
        // Chat: Matrix event, kind (text, voice, image, …), attachment present
        String eid = "", kind = "text"; boolean hasMedia;
        Bubble(long id, String text, String head, boolean mine, int type) { this.id = id; this.text = text; this.head = head; this.mine = mine; this.type = type; }
    }

    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    final RectF r = new RectF();
    final float k;
    final List<Bubble> b = new ArrayList<>();
    String title = "";
    int focus = -1, width = -1, start = -1; // start: message selected initially
    float top, total;

    Bubbles(Context c) { super(c); k = Ui.scale(c); setFocusable(true); setDefaultFocusHighlightEnabled(false); p.setTypeface(Ui.FONT); }

    float lineH() { return 22 * k * 1.12f; }

    /** New content; start = the message selected first (-1 = the last). */
    void set(String title, List<Bubble> l, int start) {
        this.title = title;
        b.clear(); b.addAll(l);
        this.start = start < 0 ? b.size() - 1 : start;
        width = -1;
        invalidate();
    }

    Bubble selected() { return focus >= 0 && focus < b.size() ? b.get(focus) : null; }

    void layout() {
        width = getWidth();
        float max = width - 5 * k - 82 * k - 24 * k, y = 14 * k;
        p.setTextSize(22 * k);
        for (Bubble x : b) {
            x.lines.clear();
            wrap(p, x.text, max, x.lines);
            x.y = y;
            x.h = 20 * k + x.lines.size() * lineH() + 14 * k;
            y += x.h + 8 * k;
        }
        total = y;
        focus = start;
        if (focus >= 0) {
            Bubble f = b.get(focus);
            top = f.h > getHeight() || focus < b.size() - 1 ? f.y - 4 * k : f.y + f.h - getHeight() + 8 * k;
        }
        clamp();
    }

    static void wrap(Paint p, String s, float w, List<String> out) {
        for (String para : (s == null ? "" : s).split("\n", -1)) {
            if (para.isEmpty()) { out.add(""); continue; }
            while (!para.isEmpty()) {
                int n = p.breakText(para, true, w, null);
                if (n < para.length()) { int sp = para.lastIndexOf(' ', n); if (sp > 0) n = sp + 1; }
                if (n <= 0) n = 1;
                out.add(para.substring(0, n).trim());
                para = para.substring(n);
            }
        }
    }

    void clamp() { top = Math.max(0, Math.min(top, Math.max(0, total - getHeight()))); }

    /** d = +1 down, -1 up; false at the end (down: on to the write field). */
    boolean scroll(int d) {
        if (b.isEmpty() || focus < 0) return false;
        float hh = getHeight(), page = hh - 2 * lineH();
        Bubble f = b.get(focus);
        if (d > 0) {
            if (f.y + f.h > top + hh) { top = Math.min(top + page, f.y + f.h - hh + 8 * k); }
            else if (focus < b.size() - 1) {
                f = b.get(++focus);
                if (f.h > hh) top = f.y - 4 * k;
                else if (f.y + f.h > top + hh) top = f.y + f.h - hh + 8 * k;
            } else return false;
        } else {
            if (f.y < top) { top = Math.max(top - page, f.y - 4 * k); }
            else if (focus > 0) {
                f = b.get(--focus);
                if (f.h > hh) top = f.y + f.h - hh + 8 * k;
                else if (f.y < top) top = f.y - 4 * k;
            } else { if (top > 0) { top = 0; invalidate(); return true; } return false; }
        }
        clamp();
        invalidate();
        return true;
    }

    @Override protected void onDraw(Canvas c) {
        c.drawColor(Ui.BG);
        if (getWidth() != width) layout();
        float w = getWidth();
        // The conversation name now lives in a fixed header bar (MainActivity), no longer scrolling along here.
        for (int i = 0; i < b.size(); i++) {
            Bubble x = b.get(i);
            float y = x.y - top;
            if (y + x.h < 0 || y > getHeight()) continue;
            boolean f = i == focus;
            p.setTextSize(16 * k); p.setColor(f ? Ui.FG : Ui.DIM);
            float dw = p.measureText(x.head);
            c.drawText(x.head, x.mine ? w - 5 * k - 11 * k - dw : 5 * k + 11 * k, y + 15 * k, p);
            p.setTextSize(22 * k);
            float tw = 0;
            for (String line : x.lines) tw = Math.max(tw, p.measureText(line));
            float bw = tw + 24 * k, bx = x.mine ? w - 5 * k - bw : 5 * k;
            r.set(bx, y + 20 * k, bx + bw, y + x.h);
            p.setStyle(Paint.Style.FILL);
            if (x.mine) p.setColor(f ? 0x59ffffff : 0x1affffff);
            else p.setColor(f ? Ui.FG : 0x33ffffff);
            c.drawRoundRect(r, 12 * k, 12 * k, p);
            p.setColor(x.mine ? (f ? Ui.FG : Ui.DIM) : (f ? 0xff1e1e1e : 0xccffffff));
            float ty = y + 20 * k + 5 * k + lineH() * 0.82f;
            for (String line : x.lines) { c.drawText(line, bx + 12 * k, ty, p); ty += lineH(); }
        }
        if (total > getHeight()) { // position in the conversation: thin bar on the right
            float h = getHeight(), len = Math.max(8 * k, h * h / total), y = (h - len) * top / Math.max(1, total - h);
            p.setColor(Ui.FAINT);
            c.drawRect(w - 3 * k, y, w, y + len, p);
        }
    }
}
