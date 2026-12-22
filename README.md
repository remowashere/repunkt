# repunkt

**Reclaim your Punkt MP02.** repunkt is a community project for the
first-generation [Punkt MP02](https://www.punkt.ch/) keypad phone
(Qualcomm `msm8909go`, Android 8.1 Go). It starts where the stock firmware
stops.

Everything here is built from scratch and MIT-licensed. The foundation is **the
hack** — unlocking the phone and getting your own code onto it. On top of that
open base we build the software that makes an MP02 genuinely yours: a launcher,
a messenger, and more over time.

> You work on **your own** device. Unlocking wipes it and carries a real brick
> risk. Nothing here redistributes Punkt, Qualcomm or Google firmware — you
> bring your own device and your own firmware.

---

## Start here — the hack

The hack is the primary entry point: open the bootloader, gain full partition
access, and `adb install` whatever you like. It lives in [`hack/`](hack/) as a
submodule (its own repo,
[`punkt-mp02-gen1-unlock`](https://github.com/remowashere/punkt-mp02-gen1-unlock)),
so clone with submodules:

```sh
git clone --recursive https://github.com/remowashere/repunkt.git
# already cloned?
git submodule update --init
```

The five findings it rests on:

1. **The bootloader unlocks** — the 1st gen has a working "OEM unlocking" toggle
   (`ro.oem_unlock_supported=true`; the NG closes this off).
2. **`fastboot boot` works**, and the LK bootloader matches its appended DTB.
3. **lk2nd boots** on the MP02 once its DTBs carry the right IDs.
4. **The sideload block is a single guard** in `services.jar`.
5. **The stock boot image is non-standard** and is handled by the scripts.

Step by step:

- [`hack/docs/01-bootloader-unlock.md`](hack/docs/01-bootloader-unlock.md) — unlock the bootloader
- [`hack/docs/02-lk2nd-partition-access.md`](hack/docs/02-lk2nd-partition-access.md) — full partition access via lk2nd
- [`hack/docs/03-sideloading-gate-patch.md`](hack/docs/03-sideloading-gate-patch.md) — remove the sideload block
- Reference: [`boot-image-format.md`](hack/docs/boot-image-format.md), [`hardware-profile.md`](hack/docs/hardware-profile.md)

---

## On top — the apps

Once the phone is open, this is what we run on it. These land in the repo
**step by step**; expect them to appear here as they are cleaned up and
documented.

| App | What it is | Status |
|-----|------------|--------|
| **[Alarms](alarms/)** | Alarm clock and timer: rings over the lock screen, volume ramp, snooze | ✅ in `alarms/` |
| **[Ask](ask/)** | Hold 1 on the home screen, ask Claude a question by voice; saved conversations | ✅ in `ask/` |
| ↳ **[agent-server](agent-server/)** | Speech to text + Claude (web search, "about me", reminders via maubot) for Ask (Go) | ✅ in `agent-server/` |
| **[Bold](bold/)** | Keypad launcher: app grid, phonefaces, T9 search | ✅ in `bold/` |
| **[Bunq](bunq/)** | bunq balances, transactions and transfers (typed or dictated) | ✅ in `bunq/` |
| ↳ **[Bunq Server](bunq-server/)** | Holds the bunq API key; PIN, limits and drafts for the Bunq app (Go, bunq only) | ✅ in `bunq-server/` |
| **[Calendar](calendar/)** | Agenda and month grid on the Android calendar store (DAVx5), create/edit events | ✅ in `calendar/` |
| **[Chat](chat/)** | Matrix client (via a self-hosted gateway + bridges) | ✅ in `chat/` |
| ↳ **[gateway](gateway/)** | Server-side Matrix session the Chat app talks to (Go) | ✅ in `gateway/` |
| ↳ **[helper](helper/)** | Accessibility service: hardware message button → Chat | ✅ in `helper/` |
| **[Codes](codes/)** | 2FA (TOTP/HOTP), Keystore-encrypted, import from otpauth links or Google Authenticator export | ✅ in `codes/` |
| **[Contacts](contacts/)** | T9 search, details, create/edit/delete into the synced (DAVx5) address book | ✅ in `contacts/` |
| **[Dock](dock/)** | On-demand web server on the phone: upload music, edit radio stations, add 2FA codes, arrange the launcher | ✅ in `dock/` |
| **[Maps](maps/)** | OpenStreetMap tiles, own position, place search (Nominatim), saved places | ✅ in `maps/` |
| **[Messages](messages/)** | Default SMS app: conversations, T9 compose, delivery status (no MMS) | ✅ in `messages/` |
| **[Music](music/)** | Albums (album → CD → tracks), audiobooks, radio and live Dutch pirate stations (Piraten.FM) | ✅ in `music/` |
| **[Phone](phone/)** | Default dialer: call list, T9 dialer, in-call screen (DTMF, speaker, mute, hold, call waiting) | ✅ in `phone/` |
| **[Teslakey](teslakey/)** | BLE phone key for a Tesla: pair, drive, unlock/lock (Tesla's vehicle-command protocol) | ✅ in `teslakey/` |
| **[Weather](weather/)** | Open-Meteo forecast for your location; feeds the weather on Bold's faces | ✅ in `weather/` |

Rows marked ↳ belong to the app above them: a server it talks to, or a helper that works with it.

Each app is our own work. They share a small UI layer, [`ui/`](ui/)
(`com.repunkt.ui.Ui`), that draws the MP02's keypad-menu style.

### Building

No Gradle. Each app has a `build.sh` that runs `aapt2 → javac → d8 → zipalign →
apksigner`. You bring your own Android SDK (platform `android-27` + build-tools)
and point `ANDROID_SDK` at it, or drop it in `sdk/`. First build generates a
local signing key under `keys/` (both are kept out of git).

```sh
BUILD_TOOLS=36.0.0 bash bold/build.sh      # -> bold/build/bold.apk
adb install -r bold/build/bold.apk
```

---

## Principles

- **The hack is the base.** Everything is built on an open, owner-controlled
  device — no Punkt account, no exploit, no vendor firmware.
- **Everything is ours and MIT.** Original code and documentation only.
- **Readable, Gradle-free builds.** Small scripts (`aapt2 → javac → d8 →
  apksigner`), no heavy toolchain.
- **English throughout**, so the whole community can build along.

---

## License

[MIT](LICENSE). The [`hack/`](hack/) submodule is its own MIT-licensed repo.
