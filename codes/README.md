# Codes

A two-factor authenticator for the Punkt MP02: time-based (TOTP, RFC 6238) and counter-based (HOTP, RFC 4226)
one-time codes, in the keypad-menu style of repunkt's other apps. Plain Android API plus repunkt's own `ui/` layer;
no Gradle, no network, no camera. MIT.

## Screen and keys

The list shows one row per account, sorted by name. The focused row shows the current code large (`123 456`),
issuer · account below it and the seconds left on the right; the other rows show only the name.

| Key | List | Options / menu |
|---|---|---|
| ▲▼ | move | move |
| Punkt | HOTP: next code | choose |
| `#` | options for the focused account: **Rename**, **Delete** | on Delete: press `#` twice to delete |
| `*` | menu: **Import from Download**, **Add manually** | close the menu |
| Back | close the app | back to the list |

Text fields: Punkt = OK, Back on an empty field = cancel. Renaming to an empty name (or the original one) restores
the issuer/account name.

Codes are only on screen while the app is in front: leaving it (Back, another app, the screen going off) closes it.
The window is `FLAG_SECURE`, so codes never appear in screenshots or the recent-apps list.

## Adding accounts

- **From a file.** Put `Download/codes.txt` on the phone, one link per line (empty lines and `#` lines are ignored):
  - `otpauth://totp/Issuer:account?secret=BASE32&issuer=Issuer&algorithm=SHA1&digits=6&period=30`
  - `otpauth://hotp/Issuer:account?secret=BASE32&counter=0`
  - `otpauth-migration://offline?data=…` — Google Authenticator's "Export accounts" link (read the QR codes with
    another device and paste the text). One link can hold several accounts.

  The file is read when Codes opens and via `*` → Import from Download. New accounts are added (same secret = already
  there, skipped), then the file is overwritten with random bytes and deleted, and the screen says how many were
  imported. If saving fails the file is left alone.
- **By hand.** `*` → Add manually → name → Base32 secret (A–Z and 2–7; spaces and case don't matter). Added as TOTP,
  SHA-1, 6 digits, 30 s — the setting almost every service uses.
- **From Dock.** See below.

Supported: SHA1 / SHA256 / SHA512, 6 or 8 digits, any period from 1 s to 1 h. MD5 accounts from a Google export are
skipped (counted as unreadable).

## Storage

- Accounts are JSON, encrypted with AES-256-GCM, in app-private no-backup storage (`noBackupFilesDir/accounts.bin`:
  version byte, 12-byte IV, ciphertext + tag).
- The key is generated in and never leaves the Android Keystore (`AndroidKeyStore`, alias `com.repunkt.codes.vault`).
  Uninstalling the app (or clearing its data) destroys the key: the accounts are then gone for good. Keep the
  original QR codes / recovery codes of your services.
- `allowBackup="false"`; nothing is logged. There is no export.

## Contract for other apps: `com.repunkt.codes.ADD`

Dock (`com.repunkt.dock`, the on-device web server) hands new accounts to Codes through an activity:

| | |
|---|---|
| Activity | `com.repunkt.codes.AddActivity` (exported) |
| Guarded by | `com.repunkt.codes.permission.ADD`, `protectionLevel="signature"` — only apps signed with the same key as Codes (repunkt's own) can start it. The caller must declare `<uses-permission android:name="com.repunkt.codes.permission.ADD" />`. |
| Intent | action `com.repunkt.codes.ADD`, category `DEFAULT` |
| Extra `uri` (String) | one `otpauth://totp/…`, `otpauth://hotp/…` or `otpauth-migration://offline?data=…` link (max 64 KB) |
| On screen | "Add N accounts?" with the names listed (up/down to scroll). Punkt = add, Back = cancel. Shown on top of the caller. |
| Result | `RESULT_OK` + int extra `added` (0 if all were already there), or `RESULT_CANCELED` + String extra `error` (unreadable link, vault locked, cancelled, …). |

Duplicates are skipped. Start it with `startActivityForResult` (no `FLAG_ACTIVITY_NEW_TASK`, or the result is lost).
Secrets never go back to the caller and there is no way to read or export accounts.

## Check

`bash codes/test/run.sh` runs plain-Java checks on the computer (not in the APK): the RFC 6238 and RFC 4226 test
vectors, Base32, otpauth parsing and a hand-built Google export payload. The app runs the same RFC vectors at start;
if they ever fail the bottom line says **SELF-TEST FAILED**.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash codes/build.sh
adb install -r codes/build/codes.apk
adb shell pm grant com.repunkt.codes android.permission.READ_EXTERNAL_STORAGE
adb shell pm grant com.repunkt.codes android.permission.WRITE_EXTERNAL_STORAGE
```
(Without the grants the app asks for storage access the first time it imports.)
