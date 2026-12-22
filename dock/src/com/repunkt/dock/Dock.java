package com.repunkt.dock;

import android.os.Handler;
import android.os.Looper;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Process-wide state shared by the service, the HTTP server and the screen. */
final class Dock {
    private Dock() { }

    static final int PORT = 8080;

    static volatile boolean running;
    static volatile String url;      // "http://10.0.0.5:8080" while running
    static volatile String code;     // pairing code of this session
    static volatile String client;   // last signed-in client ip
    static volatile String activity; // e.g. "Receiving Album X — 45%"
    static volatile String reason;   // why it stopped / could not start

    /** Called on the main thread when anything above changes; set by the visible screen. */
    static volatile Runnable listener;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static long lastPost;

    static void changed() {
        MAIN.post(() -> { Runnable r = listener; if (r != null) r.run(); });
    }

    /** Like changed(), but at most four times a second (upload progress). */
    static synchronized void changedSoon() {
        long now = System.currentTimeMillis();
        if (now - lastPost < 250) return;
        lastPost = now;
        changed();
    }

    // ---------- hand-off of a 2FA URI to the Codes app ----------

    /** One request from the browser to add a code. The URI is dropped as soon as Codes has it. */
    static final class Handoff {
        final String id;
        volatile String uri;
        volatile String state = "waiting";   // waiting, started, added, cancelled, error
        volatile int added;
        volatile String error;
        final long created = System.currentTimeMillis();
        volatile long done;
        Handoff(String id, String uri) { this.id = id; this.uri = uri; }
        boolean open() { return "waiting".equals(state) || "started".equals(state); }
        void finish(String s, String err) { state = s; error = err; uri = null; done = System.currentTimeMillis(); }
    }

    static final Map<String, Handoff> HANDOFFS = new ConcurrentHashMap<>();

    /** The open hand-off, if any (only one at a time). */
    static Handoff openHandoff() {
        long now = System.currentTimeMillis();
        Handoff open = null;
        for (Iterator<Handoff> it = HANDOFFS.values().iterator(); it.hasNext(); ) {
            Handoff h = it.next();
            if ("waiting".equals(h.state) && now - h.created > 60_000) h.finish("error", "The phone did not open Codes");
            if (!h.open() && now - h.done > 600_000) { it.remove(); continue; }
            if (h.open()) open = h;
        }
        return open;
    }

    static void clearHandoffs() {
        for (Handoff h : HANDOFFS.values()) if (h.open()) h.finish("error", "Dock was stopped");
        for (Handoff h : HANDOFFS.values()) h.uri = null;
    }
}
