# Alarms

Alarm clock and countdown timer for the Punkt MP02, in the keypad-menu style of repunkt's other apps.
Plain Android API plus repunkt's own `ui/` layer; no Gradle. MIT.

Built to not miss: the single next ring is set with `AlarmManager.setAlarmClock()` (exact, fires in doze, shows as
the system's "next alarm" — the launcher can read it with `getNextAlarmClock()`), it is re-armed after every boot,
clock or time-zone change and app update, and a ring is never silent.

## Keys

| Screen | Keys |
|---|---|
| List | ▲▼ move · Punkt on/off (on a snooze or timer row: cancel) · `#` edit · `*` new alarm · Back close |
| Edit | Punkt changes the focused row: Time, Repeat, Label, Sound (plays while you scroll), Vibrate, Snooze (5/9/10/15/20/30 min), Delete (asks first) · Back done |
| Repeat | Punkt toggles Mon…Sun; Weekdays / Weekend / Every day / Once set them all |
| Time | type 4 digits, e.g. `0645` (`7` alone becomes `07`); live "Rings in …" · Punkt save · Back delete a digit / leave |
| Timer | type h mm ss from the right (`500` = 5 min, `13000` = 1 h 30 min) · Punkt start |
| **Ringing** | **Punkt, any digit, ▲▼, `*` or Call = snooze** · **hold `#` (or Back) for 1.5 s = stop** |

Stopping needs a deliberate 1.5 s hold so a bumped key cannot switch an alarm off; a short press of `#` or Back does
nothing. Keys in the first 0.6 s of the ring screen are ignored.

The list ends with **Test ring in 10 s**, for trying the whole chain (lock the phone and wait).

## Ringing

- Foreground service, partial wake lock; the screen is switched on and the ring screen (time + label, large) is shown
  over the lock screen.
- Sound on the alarm stream (`USAGE_ALARM`), looping, rising from 15 % to full over 30 s; vibrates if set.
  Order of tries: the chosen sound → the system's default alarm sound → a beep tone generated in code → `ToneGenerator`.
  A watchdog checks after 3 s that something is really playing.
- If the alarm volume is at 0 it is raised to half for the ring and put back afterwards.
- Nobody answers for 10 minutes: it snoozes by itself once; unanswered again, it stops.
- Snooze length is per alarm (default 9 min); a timer's snooze is 1 min.
- A ring missed by at most 30 minutes (phone off, clock moved) rings as soon as it can; older ones are dropped
  (one-off alarms switch off).

## Data

Everything is one JSON string in device-protected storage (`/data/user_de/0/com.repunkt.alarms/shared_prefs/alarms.xml`),
so the schedule can be read during a locked boot. Logcat tag `repunkt.alarms` shows every schedule and ring.

## Other apps

Handles the standard `AlarmClock` intents: `SET_ALARM` (hour, minutes, message, days, vibrate, ringtone, skip UI),
`SHOW_ALARMS`, `DISMISS_ALARM`, `SNOOZE_ALARM`, `SET_TIMER` (length, message, skip UI) and `SHOW_TIMERS`.
`VALUE_RINGTONE_SILENT` is ignored on purpose. For example:

```
adb shell am start -a android.intent.action.SET_ALARM --ei android.intent.extra.alarm.HOUR 7 \
  --ei android.intent.extra.alarm.MINUTES 30 --es android.intent.extra.alarm.MESSAGE Work --ez android.intent.extra.alarm.SKIP_UI true
adb shell am start -a android.intent.action.SET_TIMER --ei android.intent.extra.alarm.LENGTH 120
```

## Device notes

- The MP02 uses full-disk encryption: after a reboot nothing (no app, no alarm) runs until the PIN is entered.
  The app is direct-boot aware anyway, for devices with file-based encryption.
- Force-stopping the app (Settings → Apps → Force stop) cancels its alarms until it is opened again — Android rule.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash alarms/build.sh
adb install -r alarms/build/alarms.apk
```
