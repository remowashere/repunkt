package gh.remowashere.bold;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * Counter in the menu (like app badges). Android Go allows no access to notifications; so an app reports
 * its own status with the common badge signal that many launchers understand:
 *
 *   Intent "android.intent.action.BADGE_COUNT_UPDATE"
 *     badge_count (int), badge_count_package_name (String), badge_count_class_name (String, optional)
 *
 * The launcher receives it while running (as the home screen almost always), and remembers the status.
 */
final class Counter extends BroadcastReceiver {
    static final String ACTION = "android.intent.action.BADGE_COUNT_UPDATE";
    static volatile Runnable onChange;

    static SharedPreferences sp(Context c) { return c.getSharedPreferences("zaehler", Context.MODE_PRIVATE); }

    static int count(Context c, String pkg) { return sp(c).getInt(pkg, 0); }

    @Override public void onReceive(Context c, Intent i) {
        String p = i.getStringExtra("badge_count_package_name");
        if (p == null || p.isEmpty()) return;
        int n = Math.max(0, i.getIntExtra("badge_count", 0));
        if (sp(c).getInt(p, 0) == n) return;
        sp(c).edit().putInt(p, n).apply();
        Runnable r = onChange;
        if (r != null) r.run();
    }
}
