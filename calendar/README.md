# Calendar

Agenda, month grid and simple event editing for the Punkt MP02, in the keypad-menu style of repunkt's other apps.
Plain Android API plus repunkt's own `ui/` layer; no Gradle, no network. MIT.

## Where the events come from

The app reads and writes only the phone's own calendar store (`CalendarContract`, the AOSP CalendarProvider).
A sync app such as **DAVx5** fills it from CalDAV (iCloud, Nextcloud, …) and uploads every change made here:
new events, edits and deletes all go through the provider as an ordinary app, so the sync app sees them as local changes.

- Only calendars that are **visible and synced** are shown. Occurrences are read through `Instances`, so repeating
  events appear on every day they happen.
- New events go into writable calendars only (access level contributor or higher). The default is the calendar you
  chose last, otherwise the one with the most events.
- **View only:** repeating events (and changed occurrences of them) and events in read-only calendars are shown with
  all details but cannot be edited or deleted here.
- Moving an event to another calendar saves a copy there and deletes the original (CalDAV has no move); attendees and
  other fields this app does not show are not copied.

## Keys

| | Agenda | Month |
|---|---|---|
| ▲ ▼ | move (day lines are skipped; at either end older/newer days load) | a week back / ahead |
| Punkt | open the event (on "Nothing planned": new event) | that day in the agenda |
| 4 / 6 | previous / next day with events | a day back / ahead |
| 1 / 3 | a week back / ahead | a month back / ahead |
| 0 | today | today |
| 5 | new event on the focused day | new event on that day |
| # | month grid | agenda |
| * | menu: new event, agenda/month, today, go to date, sync now | same |
| Back | close (or back to the month you came from) | close |

The agenda lists today and the next 60 days; each day has a day line, all-day events first. The focused row shows
"until 10:30 · location · calendar" below it, and the bottom line names the focused day.

**Event:** ▲▼ scroll through title, time, location, calendar, reminders and notes. Punkt on *Edit* edits;
`#` twice (or Punkt on *Delete*, then `#`) deletes. Back returns.

**New / edit:** ▲▼ choose a field, Punkt changes it, `#` (or *Save*) saves, Back twice discards.

- Title, location, notes: the phone's T9 keyboard; Punkt takes the text.
- Date and times are typed as digits straight on the keypad, with a live preview:
  date `2412` = 24 Dec (the nearest year), `241227` or `24122027` with a year, `24` = the nearest 24th;
  time `0930` or `930` = 09:30, `14` = 14:00. Back deletes a digit, and leaves when empty.
- End: pick a length (15 min … 4 h, or 1 … 14 days for all-day events) or type an end time / last day.
  An end time before the start means the next day.
- Reminder: none, at the start, 5/15/30 min, 1 h or 1 day before (default 15 min). Editing an event with several
  reminders keeps them all unless you change the reminder.
- Times are saved in the phone's time zone; all-day events as UTC midnights, as the calendar store expects.

## For other apps

- `ACTION_VIEW` on `content://com.android.calendar/events/<id>` shows that event (`beginTime`/`endTime` extras pick
  the occurrence); `ACTION_EDIT` opens it in the form when it may be changed.
- `ACTION_INSERT` on `Events.CONTENT_URI` opens a new event, filled from the extras `title`, `beginTime`, `endTime`
  (ms; `begin`/`end` accepted too), `allDay`, `eventLocation` and `description`. The result carries the new event's URI.
- `ACTION_VIEW` on `content://com.android.calendar/time/<ms>` opens the agenda on that day.

In each case the app closes again when that one thing is done.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash calendar/build.sh
adb install -r calendar/build/calendar.apk
adb shell pm grant com.repunkt.calendar android.permission.READ_CALENDAR
adb shell pm grant com.repunkt.calendar android.permission.WRITE_CALENDAR
```

The app also asks for calendar access itself on first start.
