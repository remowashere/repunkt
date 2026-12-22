package com.repunkt.phone;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.InCallService;
import java.util.ArrayList;
import java.util.List;

/**
 * Our in-call service. Telecom binds it while there is any call, because we are the default dialer
 * (IN_CALL_SERVICE_UI). It keeps the call list, opens the in-call screen, holds the proximity wake lock
 * (screen off at the ear) and shows an ongoing notification to get back to the call.
 *
 * Ringing: we do not declare IN_CALL_SERVICE_RINGING, so Telecom plays the ringtone and vibrates itself,
 * honouring ringer mode and Do Not Disturb.
 */
public class CallService extends InCallService {
    static CallService I;
    static final int ID = 2;
    static final String CHANNEL = "ongoing";

    /** The in-call screen registers here to hear about any change. */
    interface Listener { void changed(); }
    static Listener listener;

    PowerManager.WakeLock proximity;

    final Call.Callback cb = new Call.Callback() {
        @Override public void onStateChanged(Call call, int state) { update(); }
        @Override public void onDetailsChanged(Call call, Call.Details d) { update(); }
    };

    @Override public void onCreate() {
        super.onCreate();
        I = this;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
            proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "repunkt:proximity");
    }

    @Override public void onDestroy() {
        releaseProximity();
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(ID);
        if (I == this) I = null;
        super.onDestroy();
    }

    @Override public void onCallAdded(Call call) {
        call.registerCallback(cb);
        showScreen();
        update();
    }

    @Override public void onCallRemoved(Call call) {
        call.unregisterCallback(cb);
        update();
    }

    @Override public void onCallAudioStateChanged(CallAudioState s) { update(); }

    void showScreen() {
        startActivity(new Intent(this, InCallActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Recompute everything that depends on the calls: proximity lock, notification, screen. */
    void update() {
        List<Call> calls = getCalls();
        boolean live = false;
        for (Call c : calls) {
            int s = c.getState();
            if (s == Call.STATE_ACTIVE || s == Call.STATE_DIALING || s == Call.STATE_CONNECTING || s == Call.STATE_HOLDING) live = true;
        }
        // Screen off at the ear, but not on speaker (then you look at the screen).
        if (live && !speaker()) acquireProximity(); else releaseProximity();
        notification(calls);
        if (listener != null) listener.changed();
    }

    void acquireProximity() { if (proximity != null && !proximity.isHeld()) proximity.acquire(); }

    void releaseProximity() {
        // RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY: stay dark until the phone leaves the ear.
        if (proximity != null && proximity.isHeld()) proximity.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY);
    }

    void notification(List<Call> calls) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (calls.isEmpty()) { nm.cancel(ID); return; }
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.ongoing_channel), NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
        Call c = primary(calls);
        PendingIntent open = PendingIntent.getActivity(this, 0,
            new Intent(this, InCallActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(stateText(this, c))
            .setContentText(name(this, c))
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setContentIntent(open);
        long t = c.getDetails().getConnectTimeMillis();
        if (c.getState() == Call.STATE_ACTIVE && t > 0) b.setWhen(t).setUsesChronometer(true).setShowWhen(true);
        nm.notify(ID, b.build());
    }

    // ---------- call actions used by the screen ----------

    List<Call> calls() { return new ArrayList<>(getCalls()); }

    boolean speaker() {
        CallAudioState s = getCallAudioState();
        return s != null && s.getRoute() == CallAudioState.ROUTE_SPEAKER;
    }

    boolean muted() {
        CallAudioState s = getCallAudioState();
        return s != null && s.isMuted();
    }

    void toggleSpeaker() {
        setAudioRoute(speaker() ? CallAudioState.ROUTE_WIRED_OR_EARPIECE : CallAudioState.ROUTE_SPEAKER);
    }

    void toggleMute() { setMuted(!muted()); }

    // ---------- helpers ----------

    /** The call the screen is about: a ringing one first, then dialling/active, then held. */
    static Call primary(List<Call> calls) {
        int[] order = {Call.STATE_RINGING, Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT,
            Call.STATE_ACTIVE, Call.STATE_HOLDING};
        for (int s : order) for (Call c : calls) if (c.getState() == s) return c;
        return calls.isEmpty() ? null : calls.get(0);
    }

    static String number(Call c) {
        if (c == null || c.getDetails().getHandle() == null) return "";
        String n = c.getDetails().getHandle().getSchemeSpecificPart();
        return n == null ? "" : n;
    }

    /** Contact name, else the network's caller name, else the number, else "Unknown". */
    static String name(Context ctx, Call c) {
        if (c == null) return "";
        String n = number(c);
        String who = Contacts.lookup(ctx, n);
        if (who == null) {
            String d = c.getDetails().getCallerDisplayName();
            if (d != null && !d.isEmpty()) who = d;
        }
        if (who == null) who = n.isEmpty() ? ctx.getString(R.string.unknown) : Dial.pretty(ctx, n);
        return who;
    }

    static String stateText(Context ctx, Call c) {
        if (c == null) return ctx.getString(R.string.call_ended);
        switch (c.getState()) {
            case Call.STATE_RINGING: return ctx.getString(R.string.incoming);
            case Call.STATE_DIALING: case Call.STATE_CONNECTING: case Call.STATE_SELECT_PHONE_ACCOUNT:
                return ctx.getString(R.string.calling);
            case Call.STATE_ACTIVE: return ctx.getString(R.string.in_call);
            case Call.STATE_HOLDING: return ctx.getString(R.string.on_hold);
            case Call.STATE_DISCONNECTING: case Call.STATE_DISCONNECTED: return ctx.getString(R.string.call_ended);
            default: return ctx.getString(R.string.in_call);
        }
    }
}
