# Teslakey

A Bluetooth Low Energy **phone key for a Tesla**, running on the keypad phone.
Opening the app turns the phone into a key: it keeps an authenticated BLE session
with the car so you can **drive away**, and lets you **unlock / lock** from the keypad.

It implements Tesla's own [vehicle-command](https://github.com/teslamotors/vehicle-command)
BLE protocol (the `vcsec` / `universal_message` / `signatures` messages) with a tiny
hand-written protobuf reader/writer — no third-party libraries, only the Android API.

## What works

- **Pairing** — enrolls this phone's key in the car. Needs a physical **key-card tap**
  on the centre console (the app can't enrol itself without the owner at the car).
- **Drive** — with the key active, the car treats the phone as a present key, so you can
  shift into drive. This is passive (no command sent).
- **Unlock / lock** — signed VCSEC commands (`RKE_ACTION_UNLOCK` / `RKE_ACTION_LOCK`)
  over the live session.

> Note: on cars with UWB (e.g. Model 3 "Highland"), proximity-based walk-up unlock and
> walk-away lock are reserved for the car's UWB path and are **not** available to a
> BLE-only key. Drive works; the doors are operated from the keypad instead.

## Keys

| Key | Action |
|-----|--------|
| open app | become the key automatically |
| **4** | unlock |
| **6** | lock |
| **1** | (re)pair — needs a key-card tap on the console |
| **3** | (re)activate the key |
| **2** | verify session (diagnostic, sends no command) |
| **0** | stop |
| **#** | show / hide the raw log |

## Crypto, in short

P-256 key pair in app storage → ECDH with the car's public key → `SHA-1(X)[:16]` is the
shared key `K`. The session handshake is verified with `HMAC-SHA256`; commands are signed
with **AES-128-GCM** (12-byte nonce, AAD = `SHA-256(metadata)`), where the metadata TLV
carries the signature type, domain, VIN, epoch, expiry and a monotonic counter.

## Setup

1. Put the car's **VIN** in `vin.txt` in the app's external files dir
   (`Android/data/com.repunkt.teslakey/files/vin.txt`). It is the session personalisation
   and is intentionally **not** part of the source.
2. Open the app near the car, press **1**, and tap your Tesla **key card** on the console.
   "Phone Key" should then appear in the Tesla app.
3. From then on, opening the app makes the phone your key.

## Build

```sh
BUILD_TOOLS=36.0.0 bash teslakey/build.sh     # -> teslakey/build/teslakey.apk
adb install -r teslakey/build/teslakey.apk
```

Use it only with a car you own or are authorised to operate.
