package com.repunkt.messages;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.provider.Telephony;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything that reads or writes the system SMS store (Telephony.Sms).
 *
 * Conversations are built from the SMS rows themselves (grouped by thread_id) rather than from the
 * threads table: simple, and it never shows empty or MMS-only threads we cannot open anyway.
 * Writing only takes effect while we are the default SMS app; otherwise the provider ignores it.
 */
final class Store {
    private Store() { }

    /** One conversation in the list. */
    static final class Conv {
        long thread;
        String address, name, snippet;
        long date;
        int type, unread;
    }

    /** One SMS in a conversation. */
    static final class Msg {
        long id, date;
        String body, address;
        int type, status;
        boolean mine() { return type != Telephony.Sms.MESSAGE_TYPE_INBOX; }
    }

    static final int MAX_SCAN = 5000;   // rows read for the conversation list
    static final int MAX_THREAD = 300;  // newest messages shown in a conversation

    static List<Conv> conversations(Context c) {
        Map<Long, Conv> m = new LinkedHashMap<>();
        String[] cols = {Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
            Telephony.Sms.DATE, Telephony.Sms.READ, Telephony.Sms.TYPE};
        try (Cursor k = c.getContentResolver().query(Telephony.Sms.CONTENT_URI, cols, null, null,
                Telephony.Sms.DATE + " DESC")) {
            int n = 0;
            while (k != null && k.moveToNext() && n++ < MAX_SCAN) {
                long t = k.getLong(0);
                Conv v = m.get(t);
                int type = k.getInt(5);
                if (v == null) {
                    v = new Conv();
                    v.thread = t;
                    v.snippet = k.getString(2);
                    v.date = k.getLong(3);
                    v.type = type;
                    m.put(t, v);
                }
                if (v.address == null || v.address.isEmpty()) v.address = k.getString(1);
                if (type == Telephony.Sms.MESSAGE_TYPE_INBOX && k.getInt(4) == 0) v.unread++;
            }
        } catch (Exception ignored) { } // no permission yet
        List<Conv> r = new ArrayList<>(m.values());
        for (Conv v : r) v.name = name(c, v.address);
        return r;
    }

    static List<Msg> messages(Context c, long thread) {
        List<Msg> r = new ArrayList<>();
        String[] cols = {Telephony.Sms._ID, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE,
            Telephony.Sms.STATUS, Telephony.Sms.ADDRESS};
        try (Cursor k = c.getContentResolver().query(Telephony.Sms.CONTENT_URI, cols,
                Telephony.Sms.THREAD_ID + "=?", new String[]{String.valueOf(thread)},
                Telephony.Sms.DATE + " DESC LIMIT " + MAX_THREAD)) {
            while (k != null && k.moveToNext()) {
                Msg x = new Msg();
                x.id = k.getLong(0);
                x.body = k.getString(1);
                x.date = k.getLong(2);
                x.type = k.getInt(3);
                x.status = k.isNull(4) ? -1 : k.getInt(4);
                x.address = k.getString(5);
                if (x.type == Telephony.Sms.MESSAGE_TYPE_DRAFT) continue;
                r.add(x);
            }
        } catch (Exception ignored) { }
        Collections.reverse(r); // oldest first, newest at the bottom
        return r;
    }

    static void markRead(Context c, long thread) {
        ContentValues v = new ContentValues();
        v.put(Telephony.Sms.READ, 1);
        v.put(Telephony.Sms.SEEN, 1);
        try {
            c.getContentResolver().update(Telephony.Sms.CONTENT_URI, v,
                Telephony.Sms.THREAD_ID + "=? AND " + Telephony.Sms.READ + "=0", new String[]{String.valueOf(thread)});
        } catch (Exception ignored) { }
    }

    static int unread(Context c) {
        try (Cursor k = c.getContentResolver().query(Telephony.Sms.Inbox.CONTENT_URI, new String[]{Telephony.Sms._ID},
                Telephony.Sms.READ + "=0", null, null)) {
            return k == null ? 0 : k.getCount();
        } catch (Exception e) { return 0; }
    }

    static void deleteThread(Context c, long thread) {
        try {
            c.getContentResolver().delete(ContentUris.withAppendedId(Telephony.Sms.Conversations.CONTENT_URI, thread), null, null);
        } catch (Exception ignored) { }
    }

    static void deleteMessage(Context c, long id) {
        try { c.getContentResolver().delete(ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id), null, null); }
        catch (Exception ignored) { }
    }

    /** The thread id for a number (created if new); -1 if the store is not readable. */
    static long thread(Context c, String address) {
        try { return Telephony.Threads.getOrCreateThreadId(c, address); } catch (Exception e) { return -1; }
    }

    /** thread_id of one stored message, -1 if unknown. */
    static long threadOf(Context c, Uri msg) {
        if (msg == null) return -1;
        try (Cursor k = c.getContentResolver().query(msg, new String[]{Telephony.Sms.THREAD_ID}, null, null, null)) {
            return k != null && k.moveToFirst() ? k.getLong(0) : -1;
        } catch (Exception e) { return -1; }
    }

    /** Store a received SMS in the inbox (unread). Returns the new row, or null. */
    static Uri storeIncoming(Context c, String address, String body, long sentAt, int sub) {
        ContentValues v = new ContentValues();
        v.put(Telephony.Sms.ADDRESS, address);
        v.put(Telephony.Sms.BODY, body);
        v.put(Telephony.Sms.DATE, System.currentTimeMillis());
        v.put(Telephony.Sms.DATE_SENT, sentAt);
        v.put(Telephony.Sms.READ, 0);
        v.put(Telephony.Sms.SEEN, 0);
        if (sub >= 0) v.put(Telephony.Sms.SUBSCRIPTION_ID, sub);
        try { return c.getContentResolver().insert(Telephony.Sms.Inbox.CONTENT_URI, v); }
        catch (Exception e) { return null; }
    }

    // ---- contact names ----

    private static final Map<String, String> names = Collections.synchronizedMap(new HashMap<String, String>());

    /** Contact name for a number, or the number itself. Cached for the life of the process. */
    static String name(Context c, String address) {
        if (address == null || address.isEmpty()) return "?";
        String hit = names.get(address);
        if (hit != null) return hit;
        String n = address;
        try {
            ContentResolver r = c.getContentResolver();
            Uri u = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address));
            try (Cursor k = r.query(u, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                if (k != null && k.moveToFirst() && k.getString(0) != null) n = k.getString(0);
            }
        } catch (Exception ignored) { return address; } // no contacts permission: don't cache
        names.put(address, n);
        return n;
    }

    static void forgetNames() { names.clear(); }
}
