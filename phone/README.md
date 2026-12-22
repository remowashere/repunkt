# Phone

Recent calls, a T9 dialler and the in-call screen for the Punkt MP02, in the keypad-menu style of repunkt's other apps.
Built to be the phone's **default dialer** (Android 8.1): it has the in-call service Telecom binds for every call.
Plain Android API plus repunkt's own `ui/` layer; no Gradle. MIT.

## Keys

**Recents** (home): ▲▼ move · Punkt or Call call back · `#` options (call, message, add to contacts, edit number,
delete entry, clear list) · digits or `*` start dialling · hold `#` start with `#` · Back closes.
Entries show `↙` in, `↗` out, `×` missed/rejected, and the time; repeated calls from one number are grouped.

**Dialler**: digits, `*`, `#` type · hold `0` for `+` · hold `1` (as first digit) for voicemail ·
▼▲ pick a contact suggestion (T9 on any word of the name, or digits in the number) · Call or Punkt dials ·
Back deletes a digit, hold Back clears. Call with nothing typed fills in the last number called.

**Incoming call**: Call or Punkt answer · End or hold Back reject · ▲▼ or Back silence the ringer.

**In a call**: End hang up · 0–9 tones · `*` speaker · `#` mute (hold `*`/`#` to send that tone) · ▲▼ call volume ·
Punkt menu (answer/reject a waiting call, hold, resume, swap, mute, speaker, hang up) · Call resumes a held call ·
Back leaves the screen (the call goes on; the notification or the Call key in Bold brings it back) · hold Back hang up.

## How calls work

- Every call goes through `TelecomManager.placeCall`.
- **Emergency numbers** (112 …) are placed straight away when Phone is the default dialer; otherwise Telecom refuses
  them from apps and opens the system dialer instead. `ACTION_CALL` from other apps never dials an emergency number:
  the dialler opens pre-filled. The lock screen's emergency button is the system's own emergency dialler and does not
  depend on this app.
- **MMI/USSD codes** (`*#21#`, `*101#` …) are also passed to `placeCall`; telephony recognises them and shows its own
  result dialog, as with the stock dialler. `*#06#` (IMEI) and `*#*#…#*#*` (secret codes) stay on the phone.
- **Ringing** is left to Telecom (no `IN_CALL_SERVICE_RINGING`), so ringtone, vibration, ringer mode and Do Not Disturb
  behave as before. The screen goes off at the ear via the proximity wake lock, except on speaker.
- **Missed calls**: Telecom hands the notification to the default dialer; opening Recents clears it and marks the calls read.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash phone/build.sh
adb install -r phone/build/phone.apk
for p in CALL_PHONE READ_CALL_LOG WRITE_CALL_LOG READ_CONTACTS READ_PHONE_STATE; do
  adb shell pm grant com.repunkt.phone android.permission.$p; done
adb shell telecom get-default-dialer                 # note the current one first
adb shell telecom set-default-dialer com.repunkt.phone
```

If `telecom set-default-dialer` is refused, `adb shell settings put secure dialer_default_application com.repunkt.phone`
does the same (Telecom watches that setting), or use Settings → Apps → Default apps → Phone app.
Back: the same command with the previous package.
