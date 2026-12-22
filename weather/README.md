# Weather

Current weather and a 7-day forecast for the Punkt MP02, in the keypad-menu style of repunkt's other apps.
Plain Android API plus repunkt's own `ui/` layer; no Gradle, no API key. MIT.

## What it shows

- **Now** — temperature, description and the place.
- One row per day — **Today**, **Tomorrow**, then weekday names — with min / max and the chance of rain.

Data comes from [Open-Meteo](https://open-meteo.com) (free, no key). The app refreshes when it opens (if the data
is older than 10 minutes) and in the background about once an hour while there is a network (a persisted
JobScheduler job, re-scheduled after boot).

## Place

`#` opens the place menu:

- **My location** (default) — the phone's last known position; when that is older than 30 minutes the app asks
  the network/GPS provider for one fresh fix. The name comes from Android's Geocoder if present, otherwise from
  OpenStreetMap Nominatim (looked up only when the position moves to another ~1 km cell), else rounded coordinates.
- **Search place** — type a name with the keypad, Punkt searches (Open-Meteo geocoding), Punkt picks a hit.
  That place stays fixed until "My location" is chosen again.

With no position at all the forecast is for Amsterdam, NL.

## Keys

| | |
|---|---|
| ▲ ▼ | move |
| `*` | refresh now |
| `#` | choose place |
| Punkt | choose (place menu, search hits); search (in the text field) |
| Back | up one level / delete (in the text field; on an empty field: leave) |

The bottom line shows `Updated 14:05`, `Updating …` or an error such as `No connection`.

## For the launcher: `MP02/weather.txt`

After every successful fetch (app or background job) the app writes `/sdcard/MP02/weather.txt`, UTF-8, one
`key=value` per line, atomically (`weather.txt.tmp`, then rename):

```
time=1797932700000
place=Amsterdam
now=8°, overcast
now.code=3
day.2026-12-22=overcast|5°|9°|4
day.2026-12-23=light drizzle|6°|9°|57
…                                   (7 days, today first)
```

`now.code` is the WMO weather code. Day values: `description|min°|max°|rain` where rain is the maximum
precipitation probability in percent (number only, empty when unknown). Readers should treat data older than
3 hours (`time`) as missing.

Private cache (for instant display): `files/last.json` in the app's own storage.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash weather/build.sh
adb install -r weather/build/weather.apk
adb shell pm grant com.repunkt.weather android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.repunkt.weather android.permission.ACCESS_COARSE_LOCATION
adb shell pm grant com.repunkt.weather android.permission.WRITE_EXTERNAL_STORAGE
```

The app asks for these permissions itself on first start; the `pm grant` lines are for keypad-only setups where
the dialog is awkward. Open the app once after installing so the background job gets scheduled.
