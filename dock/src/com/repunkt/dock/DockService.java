package com.repunkt.dock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;

/**
 * Foreground service that owns the HTTP server while it runs.
 * Holds a partial wake lock and a Wi-Fi lock only while serving; stops itself after
 * 15 minutes without requests or when Wi-Fi goes away.
 */
public class DockService extends Service {
    static final String STOP = "com.repunkt.dock.STOP";
    static final long IDLE_MS = 15 * 60_000L;

    static volatile DockService I;

    Server server;
    InetAddress bound;
    PowerManager.WakeLock wake;
    WifiManager.WifiLock wifiLock;
    ConnectivityManager.NetworkCallback netCb;
    final Handler h = new Handler();

    final Runnable idle = new Runnable() {
        @Override public void run() {
            Server s = server;
            if (s == null) return;
            if (System.currentTimeMillis() - s.lastRequest() > IDLE_MS && !s.busy()) {
                halt("Stopped after 15 minutes without use");
                return;
            }
            h.postDelayed(this, 30_000);
        }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        I = this;
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        startForeground(1, note(null));
        if (intent != null && STOP.equals(intent.getAction())) { halt(null); return START_NOT_STICKY; }
        if (server == null) begin();
        return START_NOT_STICKY;
    }

    void begin() {
        InetAddress a = wifiAddress(this);
        if (a == null) { halt(getString(R.string.no_wifi)); return; }
        Server s = new Server(this, a, Dock.PORT);
        try {
            s.start();
        } catch (IOException e) {
            Log.w("dock", "cannot listen: " + e);
            halt("Cannot listen on port " + Dock.PORT);
            return;
        }
        server = s;
        bound = a;
        Dock.url = "http://" + a.getHostAddress() + ":" + Dock.PORT;
        Dock.code = s.code;
        Dock.client = null;
        Dock.activity = null;
        Dock.reason = null;
        Dock.running = true;

        wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dock:server");
        wake.setReferenceCounted(false);
        wake.acquire(IDLE_MS + 120_000);
        wifiLock = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dock:server");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();

        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        netCb = new ConnectivityManager.NetworkCallback() {
            @Override public void onLost(Network n) { h.post(DockService.this::checkWifi); }
            @Override public void onLinkPropertiesChanged(Network n, LinkProperties lp) { h.post(DockService.this::checkWifi); }
        };
        cm.registerNetworkCallback(new NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), netCb);

        h.postDelayed(idle, 30_000);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(1, note(Dock.url));
        Log.i("dock", "listening on " + Dock.url);
        Dock.changed();
    }

    void checkWifi() {
        if (server == null) return;
        InetAddress a = wifiAddress(this);
        if (a == null || !a.equals(bound)) halt("Stopped: Wi-Fi connection lost");
    }

    /** Re-arm the wake lock's safety timeout on activity. */
    void touched() {
        if (wake != null) h.post(() -> { if (wake != null) wake.acquire(IDLE_MS + 120_000); });
    }

    /** Stop serving and end the service. reason is shown on the screen (null = stopped by the user). */
    void halt(String reason) {
        h.removeCallbacks(idle);
        if (server != null) { server.stop(); server = null; }
        if (netCb != null) {
            try { ((ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCb); } catch (Exception ignored) { }
            netCb = null;
        }
        if (wake != null) { if (wake.isHeld()) wake.release(); wake = null; }
        if (wifiLock != null) { if (wifiLock.isHeld()) wifiLock.release(); wifiLock = null; }
        Dock.clearHandoffs();
        Dock.running = false;
        Dock.url = null;
        Dock.code = null;
        Dock.client = null;
        Dock.activity = null;
        Dock.reason = reason;
        Dock.changed();
        if (reason != null) Log.i("dock", reason);
        stopForeground(true);
        stopSelf();
    }

    @Override public void onDestroy() {
        if (server != null) halt(null);
        I = null;
        super.onDestroy();
    }

    private Notification note(String url) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel("dock") == null) {
            NotificationChannel ch = new NotificationChannel("dock", getString(R.string.channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, DockService.class).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, "dock")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.on))
            .setContentText(url == null ? getString(R.string.starting) : url)
            .setContentIntent(open)
            .addAction(new Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .setOngoing(true)
            .setShowWhen(false)
            .build();
    }

    /** The phone's IPv4 address on Wi-Fi, or null when not connected to Wi-Fi. */
    static InetAddress wifiAddress(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) continue;
            for (LinkAddress la : lp.getLinkAddresses()) {
                InetAddress a = la.getAddress();
                if (a instanceof Inet4Address && !a.isLoopbackAddress() && Server.isPrivate(a)) return a;
            }
        }
        return null;
    }
}
