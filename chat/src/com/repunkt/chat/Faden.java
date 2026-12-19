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
 * Gespraech als Sprechblasen wie im Original (empfangen links, gesendet rechts, Datum 16 px darueber,
 * Blase hoechstens Breite − 87 px). Hoch/runter waehlt Nachricht fuer Nachricht; eine Blase, die nicht
 * auf den Bildschirm passt, wird seitenweise gelesen (2 Zeilen bleiben stehen). Zeichnet nur bei Aenderungen.
 */
final class Faden extends View {
    static final class B {
        final long id; final String text, kopf; final boolean ich; final int typ;
        final List<String> zeilen = new ArrayList<>();
        float y, h; // Lage im Inhalt
        // Chat: Matrix-Event, Art (text, voice, image, …), Bijlage vorhanden
        String eid = "", art = "text"; boolean medium;
        B(long id, String text, String kopf, boolean ich, int typ) { this.id = id; this.text = text; this.kopf = kopf; this.ich = ich; this.typ = typ; }
    }

    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    final RectF r = new RectF();
    final float k;
    final List<B> b = new ArrayList<>();
    String titel = "";
    int fokus = -1, breite = -1, start = -1; // start: zu Beginn gewaehlte Nachricht
    float oben, gesamt;

    Faden(Context c) { super(c); k = Ui.scale(c); setFocusable(true); setDefaultFocusHighlightEnabled(false); p.setTypeface(Ui.FONT); }

    float zh() { return 22 * k * 1.12f; }

    /** Neuer Inhalt; start = Nachricht, die zuerst gewaehlt ist (-1 = die letzte). */
    void set(String titel, List<B> l, int start) {
        this.titel = titel;
        b.clear(); b.addAll(l);
        this.start = start < 0 ? b.size() - 1 : start;
        breite = -1;
        invalidate();
    }

    B gewaehlt() { return fokus >= 0 && fokus < b.size() ? b.get(fokus) : null; }

    void anordnen() {
        breite = getWidth();
        float max = breite - 5 * k - 82 * k - 24 * k, y = 14 * k;
        p.setTextSize(22 * k);
        for (B x : b) {
            x.zeilen.clear();
            wrap(p, x.text, max, x.zeilen);
            x.y = y;
            x.h = 20 * k + x.zeilen.size() * zh() + 14 * k;
            y += x.h + 8 * k;
        }
        gesamt = y;
        fokus = start;
        if (fokus >= 0) {
            B f = b.get(fokus);
            oben = f.h > getHeight() || fokus < b.size() - 1 ? f.y - 4 * k : f.y + f.h - getHeight() + 8 * k;
        }
        klemmen();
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

    void klemmen() { oben = Math.max(0, Math.min(oben, Math.max(0, gesamt - getHeight()))); }

    /** d = +1 runter, -1 hoch; false am Ende (unten: weiter zum Schreibfeld). */
    boolean bewegen(int d) {
        if (b.isEmpty() || fokus < 0) return false;
        float hh = getHeight(), seite = hh - 2 * zh();
        B f = b.get(fokus);
        if (d > 0) {
            if (f.y + f.h > oben + hh) { oben = Math.min(oben + seite, f.y + f.h - hh + 8 * k); }
            else if (fokus < b.size() - 1) {
                f = b.get(++fokus);
                if (f.h > hh) oben = f.y - 4 * k;
                else if (f.y + f.h > oben + hh) oben = f.y + f.h - hh + 8 * k;
            } else return false;
        } else {
            if (f.y < oben) { oben = Math.max(oben - seite, f.y - 4 * k); }
            else if (fokus > 0) {
                f = b.get(--fokus);
                if (f.h > hh) oben = f.y + f.h - hh + 8 * k;
                else if (f.y < oben) oben = f.y - 4 * k;
            } else { if (oben > 0) { oben = 0; invalidate(); return true; } return false; }
        }
        klemmen();
        invalidate();
        return true;
    }

    @Override protected void onDraw(Canvas c) {
        c.drawColor(Ui.BG);
        if (getWidth() != breite) anordnen();
        float w = getWidth();
        // De gespreksnaam staat nu in een vaste kopbalk (MainActivity), niet meer meescrollend hierin.
        for (int i = 0; i < b.size(); i++) {
            B x = b.get(i);
            float y = x.y - oben;
            if (y + x.h < 0 || y > getHeight()) continue;
            boolean f = i == fokus;
            p.setTextSize(16 * k); p.setColor(f ? Ui.FG : Ui.DIM);
            float dw = p.measureText(x.kopf);
            c.drawText(x.kopf, x.ich ? w - 5 * k - 11 * k - dw : 5 * k + 11 * k, y + 15 * k, p);
            p.setTextSize(22 * k);
            float tw = 0;
            for (String z : x.zeilen) tw = Math.max(tw, p.measureText(z));
            float bw = tw + 24 * k, bx = x.ich ? w - 5 * k - bw : 5 * k;
            r.set(bx, y + 20 * k, bx + bw, y + x.h);
            p.setStyle(Paint.Style.FILL);
            if (x.ich) p.setColor(f ? 0x59ffffff : 0x1affffff);
            else p.setColor(f ? Ui.FG : 0x33ffffff);
            c.drawRoundRect(r, 12 * k, 12 * k, p);
            p.setColor(x.ich ? (f ? Ui.FG : Ui.DIM) : (f ? 0xff1e1e1e : 0xccffffff));
            float ty = y + 20 * k + 5 * k + zh() * 0.82f;
            for (String z : x.zeilen) { c.drawText(z, bx + 12 * k, ty, p); ty += zh(); }
        }
        if (gesamt > getHeight()) { // Lage im Gespraech: duenner Balken rechts
            float h = getHeight(), len = Math.max(8 * k, h * h / gesamt), y = (h - len) * oben / Math.max(1, gesamt - h);
            p.setColor(Ui.FAINT);
            c.drawRect(w - 3 * k, y, w, y + len, p);
        }
    }
}
