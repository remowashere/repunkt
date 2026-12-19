package com.repunkt.helper;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.KeyguardManager;
import android.content.Intent;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Turns the hardware message button (KEYCODE_F1) into a system-wide shortcut to the Chat app.
 *
 * An accessibility service is the only way on Android Go to see a hardware key before the foreground
 * app does. We look at exactly one key and pass everything else straight through.
 *
 * Safety: while the device is locked we do nothing — the key is left to the keyguard, and Chat is never
 * brought up behind the lock screen. (On this FDE device the keyguard is boot-critical; it is left alone.)
 */
public class KeyService extends AccessibilityService {
    private static final String CHAT_PACKAGE = "com.repunkt.chat";
    private static final String CHAT_ACTIVITY = "com.repunkt.chat.MainActivity";

    @Override protected void onServiceConnected() {
        // Assert key-event filtering at runtime: some builds do not honour the XML flag alone.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }
    @Override public void onInterrupt() { }

    @Override protected boolean onKeyEvent(KeyEvent e) {
        if (e.getKeyCode() != KeyEvent.KEYCODE_F1) return false; // every other key passes through untouched

        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km != null && km.isKeyguardLocked()) return false; // locked: leave F1 to the keyguard, never open Chat behind the lock

        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) openChat();
        return true; // swallow all F1 events (down, repeats, up) so no one else reacts to it
    }

    private void openChat() {
        try {
            startActivity(new Intent(Intent.ACTION_MAIN)
                .setClassName(CHAT_PACKAGE, CHAT_ACTIVITY)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (Exception ignored) { }
    }
}
