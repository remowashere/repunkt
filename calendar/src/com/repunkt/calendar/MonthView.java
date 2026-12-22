package com.repunkt.calendar;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;
import com.repunkt.ui.Ui;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/**
 * The month grid: weeks from Monday, the selected day inverted, today ringed, a dot under days with
 * events, and one line about the selected day along the bottom. Drawing only; keys live in the activity.
 */
final class MonthView extends View {
    final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    final float k;

    LocalDate sel = Days.today();
    /** events per day for the days on the grid (filled in by the activity after loading) */
    Map<LocalDate, Integer> counts = new HashMap<>();
    /** bottom line: about the selected day */
    String footer = "";

    MonthView(Context c) {
        super(c);
        k = Ui.scale(c);
        setFocusable(true);
        setDefaultFocusHighlightEnabled(false);
        p.setTypeface(Ui.FONT);
    }

    /** First day shown: the Monday on or before the 1st of sel's month. */
    static LocalDate gridStart(LocalDate sel) {
        LocalDate first = sel.withDayOfMonth(1);
        return first.minusDays(first.getDayOfWeek().getValue() - 1);
    }

    /** Number of week rows the month needs (4 to 6). */
    static int weeks(LocalDate sel) {
        LocalDate first = sel.withDayOfMonth(1);
        int lead = first.getDayOfWeek().getValue() - 1;
        return (lead + first.lengthOfMonth() + 6) / 7;
    }

    /** Last day shown. */
    static LocalDate gridEnd(LocalDate sel) { return gridStart(sel).plusDays(weeks(sel) * 7L - 1); }

    @Override protected void onDraw(Canvas c) {
        c.drawColor(Ui.BG);
        float w = getWidth(), h = getHeight();
        LocalDate today = Days.today();

        // month name, and the week number on the right
        p.setTypeface(Ui.FONT);
        p.setTextSize(22 * k);
        p.setColor(Ui.FG);
        c.drawText(Days.month(sel), 8 * k, 24 * k, p);
        String wk = "wk " + sel.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR);
        p.setTextSize(14 * k);
        p.setColor(Ui.DIM);
        c.drawText(wk, w - 8 * k - p.measureText(wk), 22 * k, p);

        // weekday initials
        float cw = w / 7f;
        p.setTextSize(12 * k);
        for (int i = 0; i < 7; i++) {
            String s = Days.DOW1[i];
            c.drawText(s, i * cw + (cw - p.measureText(s)) / 2, 42 * k, p);
        }

        // the grid
        int rows = weeks(sel);
        float top = 48 * k, bottom = h - 22 * k;
        float ch = Math.min(32 * k, (bottom - top) / rows);
        LocalDate d = gridStart(sel);
        for (int r = 0; r < rows; r++) {
            for (int col = 0; col < 7; col++, d = d.plusDays(1)) {
                float x = col * cw, y = top + r * ch;
                boolean inMonth = d.getMonthValue() == sel.getMonthValue();
                boolean isSel = d.equals(sel), isToday = d.equals(today);
                float cx = x + cw / 2, cy = y + ch / 2;
                if (isSel) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(Ui.FG);
                    c.drawRoundRect(x + 3 * k, y + 1 * k, x + cw - 3 * k, y + ch - 1 * k, 4 * k, 4 * k, p);
                } else if (isToday) {
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(1.5f * k);
                    p.setColor(Ui.FG);
                    c.drawRoundRect(x + 3 * k, y + 1 * k, x + cw - 3 * k, y + ch - 1 * k, 4 * k, 4 * k, p);
                    p.setStyle(Paint.Style.FILL);
                }
                String n = String.valueOf(d.getDayOfMonth());
                p.setTextSize(17 * k);
                p.setTypeface(isToday ? Typeface.create(Ui.FONT, Typeface.BOLD) : Ui.FONT);
                p.setColor(isSel ? Ui.BG | 0xff000000 : inMonth ? Ui.FG : Ui.FAINT);
                c.drawText(n, cx - p.measureText(n) / 2, cy + 4 * k, p);
                Integer cnt = counts.get(d);
                if (cnt != null && cnt > 0) {
                    p.setColor(isSel ? Ui.BG | 0xff000000 : inMonth ? Ui.FG : Ui.DIM);
                    c.drawCircle(cx, cy + 10 * k, 2f * k, p);
                }
            }
        }
        p.setTypeface(Ui.FONT);

        // about the selected day
        if (footer != null && !footer.isEmpty()) {
            p.setTextSize(14 * k);
            p.setColor(Ui.DIM);
            String s = Ui.fit(p, footer, w - 10);
            c.drawText(s, Math.max(5, (w - p.measureText(s)) / 2), h - 5 * k, p);
        }
    }
}
