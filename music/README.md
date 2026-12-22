# Music

Local music, audiobooks and internet radio for the Punkt MP02, in the keypad-menu style of repunkt's other apps.
Plain Android API plus repunkt's own `ui/` layer; no Gradle. MIT.

## What it plays

Everything is read straight from shared storage — no media database, no tags needed:

| Folder | Shown as |
|---|---|
| `Music/` | as it sits on disk: album → CD1…CDn → tracks. Folders with sub-folders offer **Play all** and **Shuffle all**. |
| `Audiobooks/` | one entry per file or folder; a folder's files are its parts. The position is remembered per book. |
| `MP02/radio.txt` | one `Name | stream URL` line per station (created with the Dutch NPO stations on first start). |
| **Piraten.FM** | Dutch pirate stations. The list comes live from `https://piraten.fm/stations/` every time it is opened (stations go on and off the air), never cached. |

Names are tidied for the small screen: `VA - ` is dropped, a prefix shared by all albums ("The Ultimate Collection …")
is left out of the list, track numbers are stripped and `Artist - Title` is shown as title with the artist below.

## Keys

Lists: ▲▼ move, Punkt open, Back up one level, `*` reload (Piraten.FM).

Player: Punkt/5 play-pause, ▲▼ volume, 8 sleep timer (15/30/45/60/90 min), Back to the list.

| | music | audiobook |
|---|---|---|
| 4 / 6 | previous / next track | 30 s back / forward |
| 1 / 3 | — | previous / next part |
| 7 / 9 | — | slower / faster |
| # | shuffle on/off | — |

## Device notes

- The MP02 has a single compress-offload audio output, and an offload output that is reopened on a track change
  stays silent. The player keeps that output busy with a muted, looping silent track, so real playback takes the
  normal PCM path where track changes work. The CPU stays awake while playing.
- Piraten.FM streams are requested as MP3 (192 kbit/s): Android 8's player starts those in ~3 s, the AAC variant took
  10–30 s. AAC is used only as a fallback.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash music/build.sh
adb install -r music/build/music.apk
adb shell pm grant com.repunkt.music android.permission.READ_EXTERNAL_STORAGE
```
