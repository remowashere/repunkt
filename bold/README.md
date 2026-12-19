# Bold

**A bold home screen for the Punkt MP02.** Big type, a six-slot app grid you
drive with the number keys, and six faces for the idle screen.

![Six faces: Swiss, Instrument, Daily, Signature, Adaptive, The Gate](screens/faces.png)
![App grid, options, index and search](screens/appviews.png)

Bold is the launcher of [**repunkt**](../README.md) — the home screen you land
on once the phone is unlocked and your own apps are on it. It reads only what is
already on the device and never goes online.

|  |  |
|---|---|
| App | **Bold** · package `gh.remowashere.bold` |
| Phone | Punkt MP02 (1st generation), Android 8.1 Go, 320×240, keys only |
| Needs | an unlocked MP02 and `adb` (see [the hack](../hack/)); the build setup below |
| Online | never — Bold only shows what is already on the phone |
| Licence | [MIT](../LICENSE), like the rest of repunkt |

---

## The idle screen

The home screen shows a face. Pick one in the status menu:
**▲** → *Face: …* → **OK** moves to the next face → **Back**.

| | Face | What it is for |
|---|---|---|
| ![](screens/01-face-swiss.png) | **Swiss** | Calm and typographic: time, date, one line with what is new. |
| ![](screens/02-face-instrument.png) | **Instrument** | A dashboard: battery, inbox and the weather as readings, plus a status bar. |
| ![](screens/03-face-daily.png) | **Daily** | Your day: the weather and the next appointment with its title. |
| ![](screens/04-face-signature.png) | **Signature** (default) | Bold hours, thin minutes; what is new and the next appointment. |
| ![](screens/05-face-adaptive.png) | **Adaptive** | Only the clock when nothing is going on; an inbox or "Up next" when something is. |
| ![](screens/06-face-gate.png) | **The Gate** | A quiet screen: just a large light clock, the date and a fine line. |

A face never shows an empty field: what is missing is left out (Instrument
falls back from the weather to the next alarm to the signal).
A crossed-out bell in the top right means the phone is silent
(hold **#** to toggle).

### Where the data comes from

| Shown | Source |
|---|---|
| Unread messages, missed calls | SMS and call log; an app can add its own count by broadcasting `BADGE_COUNT_UPDATE` |
| Next appointment | the phone's calendar, next 36 hours (`READ_CALENDAR`, e.g. DAVx⁵) |
| Weather | `/sdcard/MP02/wetter.txt`, if some app writes it; ignored after 3 hours |
| Next alarm | Android's alarm clock |
| Battery, network, signal | the phone itself |

---

## The app grid

Press **OK** (the centre key) on the home screen.

![App grid, options, index and search](screens/appviews.png)

Six apps per page, each on a fixed slot that matches the keypad:

```
 ┌───┬───┬───┐
 │ 1 │ 2 │ 3 │      1–6   open the app on that slot
 ├───┼───┼───┤      OK    open the selected app (▲▼ move)
 │ 4 │ 5 │ 6 │
 └───┴───┴───┘
   7   8   9        7 ← previous page · 8 search · 9 next page →
 *   0   #          * favourite · 0 index · # options
```

| Key | In the grid |
|---|---|
| **1–6** | open the app on that slot |
| **▲ ▼ / OK** | move the selection / open it |
| **7 / 9** | previous / next page (wraps around) |
| **8** | T9 search: type with 2–9, **Back** deletes, **OK** opens |
| **0** | index: all pages at a glance, plus *Hidden & system* |
| **\*** | favourite on / off (star on the tile) |
| **#** | options for the selected app |
| **Back** | leave search, index or options; otherwise back home |

**Options** (`#`):

1. Favourite / remove from favourites
2. Move: then **1–6** (or **7 / 9** for another page) picks the new slot, a dashed
   preview shows the swap, **OK** places it
3. Hide: the app moves to *Hidden & system*
4. App information (Android's app settings)

**Other apps.** Everything not on the grid — other apps you have installed and
hidden apps — lives in **0 → Hidden & system**. Hold **OK** on an app there to
add it to the grid.

**Counters.** An amber number on a tile is that app's unread count.

---

## Install

From the repunkt checkout, with a Mac or PC that has `adb` and the Android build
tools (see the [repunkt README](../README.md) for the toolchain):

```sh
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash bold/build.sh   # → bold/build/bold.apk
adb install -r bold/build/bold.apk
adb shell pm grant gh.remowashere.bold android.permission.READ_CALENDAR
```

**Make Bold your home screen.** Press Home on the phone, select *Bold* and then
*Always*. The MP02 has no left/right key to reach *Always*, so tap it from the
computer: take a screenshot, then `adb shell input tap <x> <y>`.

**Back to another launcher:** Settings → Apps → Bold → clear defaults, then press
Home and choose one.

### Screenshots with demo data

```sh
adb shell am start -n gh.remowashere.bold/.Bold --ez demo true --ei gesicht 0   # 0–5: Swiss … The Gate
```

Demo data is marked "DEMO" and ends with the next press of Home.

---

## Notes

- Bold is one Activity (`Launcher.java`) that owns a few swappable screens;
  `Bold.java` adds the faces and data, `Grid.java` the grid, `Faces.java` the
  face drawing, `Menu.java` the ordering, `Counter.java` the badge counts. The
  shared look lives in repunkt's `ui/` (`gh.remowashere.ui.Ui`).
- Settings are saved with `commit()`, not `apply()`: Android Go can kill the
  launcher before an `apply()` reaches the disk.
- The phone's time zone comes from the mobile network. Without a SIM it may stay
  on GMT, and times (also of appointments) are then off.
- No background service: Bold counts and reads only on resume, on screen-on and
  on real changes, and repaints on the minute tick.
- Icons: [Lucide](https://lucide.dev), ISC licence (`ICONS-LICENSE-ISC.txt`).
