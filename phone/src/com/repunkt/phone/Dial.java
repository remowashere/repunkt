package com.repunkt.phone;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.telecom.TelecomManager;
import android.telephony.PhoneNumberUtils;
import android.telephony.TelephonyManager;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Placing calls. Everything goes through TelecomManager.placeCall, which also covers:
 * - emergency numbers (112 etc.): as default dialer Telecom places them at once; if we are NOT the
 *   default dialer, Telecom refuses ACTION_CALL-style emergency calls from apps and opens the system
 *   dialer pre-filled instead (ACTION_CALL_EMERGENCY is reserved for system apps);
 * - MMI / USSD codes (*#21#, *101#, …): telephony recognises them in the dialled string and shows its own
 *   result dialog, exactly as with the stock dialer.
 * Two codes are handled here because the network must never see them: *#06# (show the IMEI) and
 * *#*#code#*#* (Android "secret code" broadcast).
 */
final class Dial {
    private Dial() { }

    private static final Pattern SECRET = Pattern.compile("^\\*#\\*#(\\d+)#\\*#\\*$");

    static boolean isEmergency(String number) {
        try { return PhoneNumberUtils.isEmergencyNumber(number); } catch (Exception e) { return "112".equals(number); }
    }

    /** True when s looks like an MMI/USSD code rather than a phone number. */
    static boolean isCode(String s) { return s.startsWith("*") || s.startsWith("#") || s.endsWith("#"); }

    /**
     * Handle a code that stays on the phone; returns a line to show, or null when s is not such a code.
     */
    static String local(Context c, String s) {
        if ("*#06#".equals(s)) {
            TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
            try {
                String imei = tm.getImei();
                return "IMEI " + (imei == null ? "?" : imei);
            } catch (SecurityException e) { return c.getString(R.string.need_phone_state); }
        }
        Matcher m = SECRET.matcher(s);
        if (m.matches()) {
            c.sendBroadcast(new Intent("android.provider.Telephony.SECRET_CODE", Uri.parse("android_secret_code://" + m.group(1))));
            return c.getString(R.string.code_sent);
        }
        return null;
    }

    /** Place a call (or run an MMI code). Returns null on success, otherwise a message to show. */
    static String call(Context c, String number) {
        number = number == null ? "" : number.trim();
        if (number.isEmpty()) return c.getString(R.string.no_number);
        String loc = local(c, number);
        if (loc != null) return loc;
        return place(c, Uri.fromParts("tel", number, null));
    }

    /** Call the voicemail box of the SIM, if one is set. */
    static String voicemail(Context c) {
        TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
        String vm = null;
        try { vm = tm.getVoiceMailNumber(); } catch (SecurityException ignored) { }
        if (vm == null || vm.isEmpty()) return c.getString(R.string.no_voicemail);
        return place(c, Uri.fromParts("voicemail", "", null));
    }

    static String place(Context c, Uri u) {
        try {
            ((TelecomManager) c.getSystemService(Context.TELECOM_SERVICE)).placeCall(u, null);
            return null;
        } catch (SecurityException e) {
            return c.getString(R.string.need_call_permission);
        } catch (Exception e) {
            return c.getString(R.string.call_failed);
        }
    }

    /** A number laid out for reading ("0612345678" → "06 12345678" style, per SIM country). */
    static String pretty(Context c, String number) {
        if (number == null || number.isEmpty()) return "";
        if (isCode(number)) return number;
        String iso = "NL";
        try {
            String s = ((TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE)).getSimCountryIso();
            if (s != null && !s.isEmpty()) iso = s.toUpperCase(Locale.ROOT);
        } catch (Exception ignored) { }
        String f = PhoneNumberUtils.formatNumber(number, iso);
        return f == null ? number : f;
    }

    static boolean isDefault(Context c) {
        try {
            return c.getPackageName().equals(((TelecomManager) c.getSystemService(Context.TELECOM_SERVICE)).getDefaultDialerPackage());
        } catch (Exception e) { return false; }
    }
}
