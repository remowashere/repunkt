package com.repunkt.calendar;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Instances;
import android.provider.CalendarContract.Reminders;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * Everything the app reads from and writes to the Android calendar store (CalendarContract).
 *
 * The phone's sync app (DAVx5) owns the calendars and uploads whatever we change here, so this class
 * only ever goes through the provider as an ordinary app: inserts and updates mark the events dirty,
 * a delete only flags the event, and the sync app does the rest.
 */
final class Store {
    private Store() { }

    /** One calendar (a CalDAV collection, once synced). */
    static final class Cal {
        long id;
        String name, account, accountType;
        int access, colour;
        boolean visible, sync;

        /** Synced and shown, so its events belong in the agenda. */
        boolean shown() { return visible && sync; }
        /** We may add and change events in it. */
        boolean writable() { return sync && visible && access >= Calendars.CAL_ACCESS_CONTRIBUTOR; }
    }

    /** One occurrence of an event (a recurring event has many), as listed. */
    static final class Inst {
        long eventId, begin, end, calId;
        String title, location;
        boolean allDay;
        LocalDate first, last;   // the calendar days it covers (all-day: in UTC, as stored)
    }

    /** One event, as stored. */
    static final class Event {
        long id = -1, calId = -1, start, end;
        String title = "", location = "", notes = "";
        boolean allDay, recurring;
        List<Integer> reminders = new ArrayList<>();  // minutes before; -1 = the calendar's default
    }

    // ---------- reading ----------

    /** All calendars by id, sorted by name. */
    static Map<Long, Cal> calendars(ContentResolver cr) {
        Map<Long, Cal> r = new LinkedHashMap<>();
        String[] p = {Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME,
            Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CALENDAR_COLOR, Calendars.VISIBLE, Calendars.SYNC_EVENTS, Calendars.ACCOUNT_TYPE};
        try (Cursor c = cr.query(Calendars.CONTENT_URI, p, null, null, Calendars.CALENDAR_DISPLAY_NAME + " COLLATE NOCASE")) {
            while (c != null && c.moveToNext()) {
                Cal k = new Cal();
                k.id = c.getLong(0);
                k.name = c.isNull(1) ? "" : c.getString(1);
                k.account = c.isNull(2) ? "" : c.getString(2);
                k.access = c.getInt(3);
                k.colour = c.getInt(4);
                k.visible = c.getInt(5) != 0;
                k.sync = c.getInt(6) != 0;
                k.accountType = c.isNull(7) ? "" : c.getString(7);
                r.put(k.id, k);
            }
        }
        return r;
    }

    /**
     * Occurrences that touch the local days from..to (inclusive), in shown calendars only, ordered by
     * start. Read through Instances, so recurring events come out expanded.
     */
    static List<Inst> instances(ContentResolver cr, LocalDate from, LocalDate to, Map<Long, Cal> cals) {
        List<Inst> r = new ArrayList<>();
        // one day of margin each side: all-day events sit at UTC midnight, not local midnight
        Uri.Builder u = Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(u, Days.start(from.minusDays(1)));
        ContentUris.appendId(u, Days.start(to.plusDays(2)));
        String[] p = {Instances.EVENT_ID, Instances.BEGIN, Instances.END, Instances.TITLE,
            Instances.EVENT_LOCATION, Instances.ALL_DAY, Instances.CALENDAR_ID};
        try (Cursor c = cr.query(u.build(), p, null, null, Instances.BEGIN + " ASC")) {
            while (c != null && c.moveToNext()) {
                Cal k = cals.get(c.getLong(6));
                if (k == null || !k.shown()) continue;
                Inst i = new Inst();
                i.eventId = c.getLong(0);
                i.begin = c.getLong(1);
                i.end = Math.max(i.begin, c.getLong(2));
                i.title = c.isNull(3) ? "" : c.getString(3).trim();
                i.location = c.isNull(4) ? "" : c.getString(4).trim();
                i.allDay = c.getInt(5) != 0;
                i.calId = c.getLong(6);
                if (i.allDay) {
                    i.first = Days.utc(i.begin);
                    i.last = i.end > i.begin ? Days.utc(i.end - 1) : i.first; // end is the exclusive midnight
                } else {
                    i.first = Days.local(i.begin);
                    i.last = i.end > i.begin ? Days.local(i.end - 1) : i.first;
                }
                if (i.last.isBefore(from) || i.first.isAfter(to)) continue;
                r.add(i);
            }
        }
        return r;
    }

    /** The stored event, with its reminders; null if gone. */
    static Event event(ContentResolver cr, long id) {
        String[] p = {Events.TITLE, Events.DTSTART, Events.DTEND, Events.DURATION, Events.ALL_DAY,
            Events.EVENT_LOCATION, Events.DESCRIPTION, Events.CALENDAR_ID, Events.RRULE, Events.RDATE,
            Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.DELETED};
        Event e = null;
        try (Cursor c = cr.query(ContentUris.withAppendedId(Events.CONTENT_URI, id), p, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getInt(12) == 0) {
                e = new Event();
                e.id = id;
                e.title = c.isNull(0) ? "" : c.getString(0).trim();
                e.start = c.getLong(1);
                e.allDay = c.getInt(4) != 0;
                e.end = !c.isNull(2) ? c.getLong(2) : e.start + duration(c.isNull(3) ? null : c.getString(3), e.allDay);
                e.location = c.isNull(5) ? "" : c.getString(5).trim();
                e.notes = c.isNull(6) ? "" : c.getString(6).trim();
                e.calId = c.getLong(7);
                e.recurring = !empty(c, 8) || !empty(c, 9) || !empty(c, 10) || !empty(c, 11);
            }
        }
        if (e == null) return null;
        try (Cursor c = cr.query(Reminders.CONTENT_URI, new String[]{Reminders.MINUTES},
                Reminders.EVENT_ID + "=?", new String[]{String.valueOf(id)}, Reminders.MINUTES + " ASC")) {
            while (c != null && c.moveToNext()) e.reminders.add(c.getInt(0));
        }
        return e;
    }

    private static boolean empty(Cursor c, int i) { return c.isNull(i) || c.getString(i).isEmpty(); }

    /** An RFC 5545 duration such as "P3600S", "PT1H30M" or "P1D", in ms; one hour (or day) if unreadable. */
    static long duration(String d, boolean allDay) {
        long fallback = allDay ? 86_400_000L : 3_600_000L;
        if (d == null) return fallback;
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("P(?:(\\d+)W)?(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?").matcher(d.trim());
        if (!m.matches()) return fallback;
        long s = 0;
        long[] unit = {604_800, 86_400, 3_600, 60, 1};
        for (int g = 1; g <= 5; g++) if (m.group(g) != null) s += Long.parseLong(m.group(g)) * unit[g - 1];
        return s > 0 ? s * 1000 : fallback;
    }

    /** Id of the writable calendar with the most events; -1 if there is none. */
    static long mostUsed(ContentResolver cr, Collection<Cal> writable) {
        Map<Long, Integer> n = new HashMap<>();
        try (Cursor c = cr.query(Events.CONTENT_URI, new String[]{Events.CALENDAR_ID}, Events.DELETED + "=0", null, null)) {
            while (c != null && c.moveToNext()) n.merge(c.getLong(0), 1, Integer::sum);
        } catch (Exception ignored) { }
        long best = -1;
        int most = -1;
        for (Cal k : writable) {
            int v = n.containsKey(k.id) ? n.get(k.id) : 0;
            if (v > most) { most = v; best = k.id; }
        }
        return best;
    }

    // ---------- writing ----------

    /**
     * Insert (id -1) or update the event; returns its id, or -1 on failure.
     * reminder: minutes before (0 = at the start), -1 = none. It replaces all reminders of the event
     * only when setReminder is true, so editing an event with several reminders keeps them.
     */
    static long save(ContentResolver cr, Event e, int reminder, boolean setReminder) {
        ContentValues v = new ContentValues();
        v.put(Events.CALENDAR_ID, e.calId);
        v.put(Events.TITLE, e.title);
        v.put(Events.EVENT_LOCATION, e.location);
        v.put(Events.DESCRIPTION, e.notes);
        v.put(Events.DTSTART, e.start);
        v.put(Events.DTEND, e.end);
        v.putNull(Events.DURATION);
        v.put(Events.ALL_DAY, e.allDay ? 1 : 0);
        // all-day events are UTC midnights by definition; timed ones keep the phone's zone
        v.put(Events.EVENT_TIMEZONE, e.allDay ? "UTC" : TimeZone.getDefault().getID());
        long id = e.id;
        if (id < 0) {
            Uri u = cr.insert(Events.CONTENT_URI, v);
            if (u == null) return -1;
            id = ContentUris.parseId(u);
            setReminder = true;
        } else if (cr.update(ContentUris.withAppendedId(Events.CONTENT_URI, id), v, null, null) < 1) {
            return -1;
        }
        if (setReminder) {
            cr.delete(Reminders.CONTENT_URI, Reminders.EVENT_ID + "=?", new String[]{String.valueOf(id)});
            if (reminder >= 0) {
                ContentValues r = new ContentValues();
                r.put(Reminders.EVENT_ID, id);
                r.put(Reminders.MINUTES, reminder);
                r.put(Reminders.METHOD, Reminders.METHOD_ALERT);
                cr.insert(Reminders.CONTENT_URI, r);
            }
        }
        return id;
    }

    /** Delete the event (the sync app removes it from the server, then from the phone). */
    static boolean delete(ContentResolver cr, long id) {
        return cr.delete(ContentUris.withAppendedId(Events.CONTENT_URI, id), null, null) > 0;
    }
}
