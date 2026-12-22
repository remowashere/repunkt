package com.repunkt.calendar;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * Dates and times as the app shows and reads them: English names, 24-hour clock, week from Monday,
 * "Tue 22 Dec". Plus the keypad parsers for typed dates ("2412") and times ("0930").
 */
final class Days {
    private Days() { }

    static final String[] DOW = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    static final String[] DOW1 = {"M", "T", "W", "T", "F", "S", "S"};
    static final String[] MON = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    static final String[] MONTH = {"January", "February", "March", "April", "May", "June", "July", "August",
        "September", "October", "November", "December"};

    static ZoneId zone() { return ZoneId.systemDefault(); }
    static LocalDate today() { return LocalDate.now(zone()); }

    /** "Tue 22 Dec" */
    static String day(LocalDate d) {
        return DOW[d.getDayOfWeek().getValue() - 1] + " " + d.getDayOfMonth() + " " + MON[d.getMonthValue() - 1];
    }

    /** "Tue 22 Dec", with the year added when it is not this year. */
    static String dayYear(LocalDate d) {
        return d.getYear() == today().getYear() ? day(d) : day(d) + " " + d.getYear();
    }

    /** "Tue 22 Dec 2026" */
    static String dayFull(LocalDate d) { return day(d) + " " + d.getYear(); }

    /** "today", "tomorrow", "yesterday" or "". */
    static String rel(LocalDate d) {
        long n = ChronoUnit.DAYS.between(today(), d);
        return n == 0 ? "today" : n == 1 ? "tomorrow" : n == -1 ? "yesterday" : "";
    }

    /** The local calendar day of an instant. */
    static LocalDate local(long ms) { return Instant.ofEpochMilli(ms).atZone(zone()).toLocalDate(); }

    /** The UTC calendar day of an instant (all-day events are stored as UTC midnights). */
    static LocalDate utc(long ms) { return Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate(); }

    /** Local midnight at the start of d, in ms. */
    static long start(LocalDate d) { return d.atStartOfDay(zone()).toInstant().toEpochMilli(); }

    /** UTC midnight at the start of d, in ms. */
    static long utcStart(LocalDate d) { return d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(); }

    /** Local time of day d + minutes, in ms (minutes may run past midnight). */
    static long at(LocalDate d, int minutes) {
        return LocalDateTime.of(d, java.time.LocalTime.MIDNIGHT).plusMinutes(minutes).atZone(zone()).toInstant().toEpochMilli();
    }

    /** Minutes since local midnight of ms. */
    static int minuteOfDay(long ms) {
        LocalDateTime t = Instant.ofEpochMilli(ms).atZone(zone()).toLocalDateTime();
        return t.getHour() * 60 + t.getMinute();
    }

    /** "09:30" */
    static String hm(long ms) { return hm(minuteOfDay(ms)); }
    static String hm(int minutes) {
        minutes = ((minutes % 1440) + 1440) % 1440;
        int h = minutes / 60, m = minutes % 60;
        return (h < 10 ? "0" : "") + h + ":" + (m < 10 ? "0" : "") + m;
    }

    /** "45 min", "1 h", "1 h 30", "2 days" */
    static String length(long minutes) {
        if (minutes <= 0) return "0 min";
        if (minutes % 1440 == 0) return minutes / 1440 + (minutes == 1440 ? " day" : " days");
        if (minutes < 60) return minutes + " min";
        long h = minutes / 60, m = minutes % 60;
        return m == 0 ? h + " h" : h + " h " + (m < 10 ? "0" : "") + m;
    }

    /** "December 2026" */
    static String month(LocalDate d) { return MONTH[d.getMonthValue() - 1] + " " + d.getYear(); }

    // ---------- keypad parsers ----------

    /**
     * A date typed as digits: "24" (day), "2412" (day + month), "241226" or "24122026".
     * Without a year (or month), the one nearest to near is taken, so "0301" typed in December
     * means next January. Returns null while incomplete or invalid.
     */
    static LocalDate parseDate(String s, LocalDate near) {
        if (s == null || !s.matches("\\d{1,8}")) return null;
        try {
            switch (s.length()) {
                case 1: case 2: {
                    int d = Integer.parseInt(s);
                    LocalDate best = null;
                    for (int dm = -1; dm <= 1; dm++) {
                        LocalDate m = near.withDayOfMonth(1).plusMonths(dm);
                        if (d < 1 || d > m.lengthOfMonth()) continue;
                        LocalDate c = m.withDayOfMonth(d);
                        if (best == null || dist(c, near) < dist(best, near)) best = c;
                    }
                    return best;
                }
                case 3: { // "912" = 9 Dec; otherwise "241" = 24 Jan
                    LocalDate a = nearestYear(Integer.parseInt(s.substring(0, 1)), Integer.parseInt(s.substring(1)), near);
                    return a != null ? a : nearestYear(Integer.parseInt(s.substring(0, 2)), Integer.parseInt(s.substring(2)), near);
                }
                case 4: return nearestYear(Integer.parseInt(s.substring(0, 2)), Integer.parseInt(s.substring(2)), near);
                case 6: return LocalDate.of(2000 + Integer.parseInt(s.substring(4)), Integer.parseInt(s.substring(2, 4)), Integer.parseInt(s.substring(0, 2)));
                case 8: return LocalDate.of(Integer.parseInt(s.substring(4)), Integer.parseInt(s.substring(2, 4)), Integer.parseInt(s.substring(0, 2)));
                default: return null;
            }
        } catch (DateTimeException e) {
            return null;
        }
    }

    private static long dist(LocalDate a, LocalDate b) { return Math.abs(ChronoUnit.DAYS.between(a, b)); }

    private static LocalDate nearestYear(int day, int month, LocalDate near) {
        if (month < 1 || month > 12 || day < 1) return null;
        LocalDate best = null;
        for (int y = near.getYear() - 1; y <= near.getYear() + 1; y++) {
            try {
                LocalDate c = LocalDate.of(y, month, day);
                if (best == null || dist(c, near) < dist(best, near)) best = c;
            } catch (DateTimeException ignored) { } // 29 Feb in a non-leap year
        }
        return best;
    }

    /** A time typed as digits: "9" = 09:00, "14" = 14:00, "930" = 09:30, "0930". Minutes of day, or -1. */
    static int parseTime(String s) {
        if (s == null || !s.matches("\\d{1,4}")) return -1;
        int h, m;
        if (s.length() <= 2) { h = Integer.parseInt(s); m = 0; }
        else { h = Integer.parseInt(s.substring(0, s.length() - 2)); m = Integer.parseInt(s.substring(s.length() - 2)); }
        if (h > 23 || m > 59) return -1;
        return h * 60 + m;
    }
}
