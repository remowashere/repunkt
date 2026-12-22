# Dock

Manage the Punkt MP02 from a browser on your home Wi-Fi: upload music and audiobooks, edit radio stations,
add 2FA codes to the Codes app, arrange the Bold launcher and check the phone's status.
Plain Android API, a small hand-written HTTP server, a single web page with vanilla JS. No Gradle, no libraries. MIT.

## Use

1. Connect the phone to Wi-Fi and open **Dock**. The screen shows an address such as `http://10.0.0.5:8080`
   and a 6-digit code.
2. Open that address in a browser on the same network and enter the code.
3. When done press **Punkt** or **Back** on the phone. Dock also stops by itself after 15 minutes without
   requests, and when Wi-Fi drops.

While it runs Dock shows an ongoing notification "Dock is on" (with a Stop button) and keeps the CPU and Wi-Fi awake.

## Tabs

| Tab | What it does |
|---|---|
| **Music** | `Music/` and `Audiobooks/` as a tree with sizes and track counts. Upload files or whole folders (button or drag and drop; folder structure is kept) into a chosen folder, with per-file and total progress and Cancel. New folder, rename, delete. Only `mp3 m4a m4b aac ogg oga opus flac wav` and cover images `jpg png`. Shows free space. |
| **Radio** | `MP02/radio.txt` (read by Music) as a Name / URL table: add, remove, reorder, **Test** plays the stream in the browser. Saved atomically; comment lines are kept (at the top). |
| **2FA** | Paste an `otpauth://` or `otpauth-migration://` link, or drop / paste a QR image (read in the browser with `BarcodeDetector` where available, e.g. Chrome; elsewhere paste the link). The phone opens the Codes app's add screen; confirm there with Punkt. Dock never stores the link. |
| **Launcher** | Bold's home view, favourites 1–3, menu order (drag or ▲▼), hide/show apps, and the 3×2-per-page grid. Save writes it to Bold in one go. |
| **Phone** | Battery, storage, Wi-Fi, device and the versions of all `com.repunkt.*` apps. |

## Security

- Listens only on the Wi-Fi address, port 8080, and only while Dock is on. Clients outside private ranges
  (10/8, 172.16/12, 192.168/16, 169.254/16) are refused. The `Host` header must be the phone's address (blocks DNS rebinding).
- Pairing code: 6 random digits per session (`SecureRandom`). A correct code gives a random 256-bit session cookie
  (`HttpOnly`, `SameSite=Strict`). 5 wrong codes block that IP until Dock restarts; 25 wrong codes in total change the code.
  All sessions end when Dock stops.
- CSRF: every API call must carry an `X-Dock: 1` header (a cross-site page cannot send it without a CORS preflight,
  which Dock never allows) and a matching `Origin` when one is sent.
- File operations are limited to `/sdcard/Music` and `/sdcard/Audiobooks`: paths are checked per segment and canonicalised,
  so `..` and symlinks cannot leave those folders. Uploads stream to a hidden `.part` file and are renamed when complete.
- Plain HTTP on your own network: anyone who can sniff your Wi-Fi traffic could read it. Keep Dock off when not in use.
- Logcat (tag `dock`) shows method, path, status and client IP only; never query strings, bodies, codes or 2FA links.

## API (for scripting)

All `/api/*` calls need `X-Dock: 1` and, after `POST /api/login {"code":"123456"}`, the `dock` cookie.
`GET /api/music`, `PUT /api/files?path=Music/Album/01.mp3` (raw body, Content-Length required), `POST /api/mkdir|rename|delete`,
`GET|PUT /api/radio`, `POST /api/2fa {"uri":…}` + `GET /api/2fa?id=…`, `GET|PUT /api/launcher`, `GET /api/status`.
Non-upload requests are limited to 64 KB.

## Other apps

- **Codes** must be installed *before* Dock (Android grants the `com.repunkt.codes.permission.ADD` permission only if it
  exists when Dock is installed; otherwise reinstall Dock).
- **Bold**'s layout provider needs `com.repunkt.bold.permission.LAYOUT` (signature level): both apps must be signed with the same key.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash dock/build.sh
adb install -r dock/build/dock.apk
adb shell pm grant com.repunkt.dock android.permission.WRITE_EXTERNAL_STORAGE
```
