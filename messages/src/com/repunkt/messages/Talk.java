package com.repunkt.messages;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.provider.Telephony;
import android.view.View;
import com.repunkt.ui.Ui;
import java.util.ArrayList;
import java.util.List;

/**
 * One conversation as bubbles, newest at the bottom: received on the left, sent on the right, a
 * small line with time and status above each. Up/down moves from message to message; a message
 * taller than the screen is read page by page. Redraws only on change.
 */
final class Talk extends View {

    static final class Bubble {
        final Store.Msg m;
        final String head;
        final List<String> lines = new ArrayList<>();
        float y, h;
        Bubble(Store.Msg m, String head) { this.m = m; this.head = head; }
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final float k;
    private final List<Bubble> b = new ArrayList<>();
    private int focus = -1, laidOut = -1;
    private float top, total;
    private long keepId = -1;   // message to keep focused across a reload
    String empty = "";

    Talk(Context c) {
        super(c);
        k = Ui.scale(c);
        setFocusable(true);
        setDefaultFocusHighlightEnabled(false);
        p.setTypeface(Ui.FONT);
    }

    private float lineH() { return 22 * k * 1.12f; }

    /** New content. Keeps the focused message if it is still there and not the last; otherwise focuses the newest. */
    void set(List<Bubble> l) {
        Bubble cur = selected();
        keepId = cur != null && focus < b.size() - 1 ? cur.m.id : -1;
        b.clear();
        b.addAll(l);
        laidOut = -1;
        invalidate();
    }

    Bubble selected() { return focus >= 0 && focus < b.size() ? b.get(focus) : null; }

    private void layout() {
        laidOut = getWidth();
        float max = getWidth() - 10 * k - 70 * k - 24 * k, y = 8 * k;
        p.setTextSize(22 * k);
        for (Bubble x : b) {
            x.lines.clear();
            wrap(x.m.body, max, x.lines);
            x.y = y;
            x.h = 18 * k + x.lines.size() * lineH() + 12 * k;
            y += x.h + 6 * k;
        }
        total = y;
        focus = b.size() - 1;
        for (int i = 0; i < b.size(); i++) if (b.get(i).m.id == keepId) focus = i;
        if (focus >= 0) {
            Bubble f = b.get(focus);
            top = f.h > getHeight() ? f.y - 4 * k : f.y + f.h - getHeight() + 6 * k;
        }
        clamp();
    }

    private void wrap(String s, float w, List<String> out) {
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

    private void clamp() { top = Math.max(0, Math.min(top, Math.max(0, total - getHeight()))); }

    /** d = +1 down, -1 up. False when there is nothing further that way. */
    boolean scroll(int d) {
        if (b.isEmpty() || focus < 0) return false;
        float hh = getHeight(), page = hh - 2 * lineH();
        Bubble f = b.get(focus);
        if (d > 0) {
            if (f.y + f.h > top + hh) top = Math.min(top + page, f.y + f.h - hh + 6 * k);
            else if (focus < b.size() - 1) {
                f = b.get(++focus);
                if (f.h > hh) top = f.y - 4 * k;
                else if (f.y + f.h > top + hh) top = f.y + f.h - hh + 6 * k;
            } else return false;
        } else {
            if (f.y < top) top = Math.max(top - page, f.y - 4 * k);
            else if (focus > 0) {
                f = b.get(--focus);
                if (f.h > hh) top = f.y + f.h - hh + 6 * k;
                else if (f.y < top) top = f.y - 4 * k;
            } else return false;
        }
        clamp();
        invalidate();
        return true;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { laidOut = -1; }

    @Override protected void onDraw(Canvas c) {
        c.drawColor(Ui.BG);
        if (laidOut != getWidth()) layout();
        float w = getWidth();
        if (b.isEmpty()) {
            p.setTextSize(20 * k); p.setColor(Ui.DIM);
            c.drawText(Ui.fit(p, empty, w - 20 * k), 10 * k, getHeight() / 2f, p);
            return;
        }
        for (int i = 0; i < b.size(); i++) {
            Bubble x = b.get(i);
            float y = x.y - top;
            if (y + x.h < 0 || y > getHeight()) continue;
            boolean f = i == focus, mine = x.m.mine();
            boolean failed = x.m.type == Telephony.Sms.MESSAGE_TYPE_FAILED;
            p.setTextSize(14 * k); p.setColor(failed ? 0xffff6a5a : f ? Ui.FG : Ui.DIM);
            float hw = p.measureText(x.head);
            c.drawText(x.head, mine ? w - 15 * k - hw : 15 * k, y + 13 * k, p);
            p.setTextSize(22 * k);
            float tw = 0;
            for (String line : x.lines) tw = Math.max(tw, p.measureText(line));
            float bw = tw + 24 * k, bx = mine ? w - 5 * k - bw : 5 * k;
            r.set(bx, y + 18 * k, bx + bw, y + x.h);
            if (mine) p.setColor(f ? 0x59ffffff : 0x1affffff);
            else p.setColor(f ? Ui.FG : 0x33ffffff);
            c.drawRoundRect(r, 12 * k, 12 * k, p);
            p.setColor(mine ? (f ? Ui.FG : Ui.DIM) : (f ? 0xff1e1e1e : 0xccffffff));
            float ty = y + 18 * k + 5 * k + lineH() * 0.82f;
            for (String line : x.lines) { c.drawText(line, bx + 12 * k, ty, p); ty += lineH(); }
        }
        if (total > getHeight()) { // where we are: a thin bar on the right
            float h = getHeight(), len = Math.max(8 * k, h * h / total), y = (h - len) * top / Math.max(1, total - h);
            p.setColor(Ui.FAINT);
            c.drawRect(w - 3 * k, y, w, y + len, p);
        }
    }
}
