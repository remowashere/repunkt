# Maps

A simple keypad map for the Punkt MP02: where am I, where is X, how far. OpenStreetMap tiles, place search with
Nominatim, saved places. Plain Android API plus repunkt's own `ui/` layer; no Gradle. MIT.

## Keys

Map:

| Key | |
|---|---|
| 2 / 8 | move north / south |
| 4 / 6 | move west / east |
| 1 or ▼ | zoom out |
| 3 or ▲ | zoom in |
| 5 | back to my position, and follow it |
| 0 | back to the target |
| # | search a place |
| * | saved places |
| Punkt | menu |
| Back | close |

Menu: **Search place**, **My location**, **Saved places**, **Save this place**, **Go to target** / **Clear target**
(only with a target), **Share coordinates**.

Search: type with the keypad (T9), Punkt searches, ▲▼ pick a result, Punkt goes there and makes it the target.
Back in the results returns to the text; Back in an empty text field cancels.

Saved places: Punkt goes there, `#` twice deletes.

**Save this place** saves the target if there is one, else your position while following, else the centre of the
map. **Share coordinates** shares the same point (coordinates + an openstreetmap.org link) and also copies it to the
clipboard.

## Screen

- Blue dot with a shaded circle: your position and its accuracy (GPS and network location, only while the app is
  open). Red ring: the target; when it is off screen a red arrow on the edge points to it.
- Bottom line: distance and compass direction from you to the target (`2.4 km NE · Station`), or the accuracy of
  your position, plus the zoom level. Top right: the required "© OpenStreetMap contributors".
- Tiles not available (offline, not cached) show a blurred coarser tile when one is in memory, else a faint grid.

## Data

| Where | What |
|---|---|
| `cache/tiles/z/x/y.png` | tile cache, capped at 50 MB (trimmed to 40 MB, least recently fetched first) |
| `files/places.json` | saved places, `[{"name","sub","lat","lon"}]` |
| shared prefs `map` | last view (centre, zoom, follow) and the current target |

## Fair use of OpenStreetMap

The tile servers and Nominatim are run by volunteers; this app follows their usage policies:
identifying User-Agent `repunkt-maps/1.0 (+https://github.com/remowashere/repunkt)`, at most two tile connections,
tiles younger than 7 days are never fetched again (older ones are revalidated with `If-Modified-Since`), only tiles
on screen are loaded — no bulk download or prefetching. Searches go out only on Punkt, at most one per second.
At most 30 decoded tiles (RGB_565, ~4 MB) are held in memory.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash maps/build.sh
adb install -r maps/build/maps.apk
adb shell pm grant com.repunkt.maps android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.repunkt.maps android.permission.ACCESS_COARSE_LOCATION
```

Location must be on: `adb shell settings put secure location_providers_allowed +gps` (and `+network`).
