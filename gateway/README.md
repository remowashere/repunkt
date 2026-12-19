# mp02-gateway (server for the app "Chat")

`Chat` reads and answers your chats (Signal, Telegram, WhatsApp … bridged into Matrix, or plain Matrix) on the
MP02. The phone does **not** do Matrix encryption itself. Instead this small gateway runs next to your own
homeserver as one more **verified session of your own account**, decrypts in memory and offers the phone a tiny
JSON API.

```
MP02 "Chat" ──HTTPS + token──> mp02-gateway ──Matrix client API──> your homeserver (+ bridges)
```

## What you need
- A Matrix account on a homeserver you run (Synapse, tuwunel/conduwuit, Conduit …), optionally with mautrix
  bridges. If you bridge Signal/Telegram, the gateway must log in as **the same account the bridges belong to**.
- A server with Docker (or Go 1.27 to build it yourself) and a reverse proxy with HTTPS.
- Another Matrix client of that account (e.g. Element X) for the one-time verification.

## Setup
```bash
cd gateway
printf 'MP02GW_PICKLE_KEY=%s\n' "$(openssl rand -hex 32)" > mp02-gateway.env && chmod 600 mp02-gateway.env
cp compose.example.yaml compose.yaml        # adapt MP02GW_HOMESERVER and the port
docker compose build

# 1. log in once (asks for the password, it is not stored)
docker compose run --rm -it -e MP02GW_USER=yourname mp02-gateway login
# 2. verify once: accept the request in Element X and compare the emoji
docker compose run --rm -it mp02-gateway verify
# 3. start
docker compose up -d
# 4. token for the phone, printed once as a ready mp02_chat.txt
docker compose run --rm mp02-gateway token --url https://chat.example.org my-mp02 > mp02_chat.txt
adb push mp02_chat.txt /sdcard/Download/ && rm mp02_chat.txt
```
Open `Chat` on the phone: it reads `Download/mp02_chat.txt` into its private settings and deletes the file.

Reverse proxy: forward `https://chat.example.org` to the gateway port. Allow requests of at least 70 s
(`/v1/wait` waits up to 60 s for new messages).

### Optional: Cloudflare Access
If the gateway sits behind Cloudflare Access, create a service token and add two lines to `mp02_chat.txt`:
```
cf_id=<Client ID>
cf_secret=<Client Secret>
```
Set `MP02GW_IP_HEADER=CF-Connecting-IP` so the limit on failed logins counts real client addresses.
Without Cloudflare nothing else is needed: the phone token is the access control.

## Configuration (environment)
| Variable | Meaning |
|---|---|
| `MP02GW_HOMESERVER` | URL of your homeserver as seen from the gateway (required for `login`) |
| `MP02GW_PICKLE_KEY` | secret that encrypts the crypto store (required; keep a copy, without it the keys are lost) |
| `MP02GW_DATA` | data folder (container: `/data`) |
| `MP02GW_LISTEN` | listen address (container: `:8090`) |
| `MP02GW_IP_HEADER` | client-IP header set by your proxy (`CF-Connecting-IP`, `X-Real-IP`); empty = connection address |
| `MP02GW_ALLOW_ALL` | `1` = also show chats without a bridge (default: only bridged chats) |
| `MP02GW_DEBUG` | `1` = debug log |

## Day to day
- **Revoke a phone:** delete its line from `data/phone-tokens` (takes effect at once). New token: step 4.
- **Backup:** stop the container and copy `data/` plus `mp02-gateway.env`.
- **Start over:** stop, delete `data/session.json` and `data/crypto.db*`, log in and verify again, and log the old
  "MP02-gateway" session out in Element X.

## Security model
- Messages are end-to-end encrypted up to your server; the gateway decrypts there, like the bridges already do.
  Readable text exists only in memory and on its way to the phone (HTTPS). On disk are the encrypted key store
  and the session token.
- The phone never gets your Matrix password or access token, only a gateway token you can revoke.
- Failed token checks: after 10 within 10 minutes the address is blocked for a while.
- Messages from before the gateway existed have no keys yet. The gateway asks for them; bridges with
  `encryption.allow_key_sharing` and a verified gateway session answer. Otherwise they show as "not readable yet".

## API (for the app)
All endpoints need `Authorization: Bearer <phone token>`; answers are JSON (`{"error": …}` on failure).

| | | |
|---|---|---|
| GET | `/v1/health` | no token needed |
| GET | `/v1/rooms` | chats: id, name, service, preview, ts, unread; plus `version` |
| GET | `/v1/rooms/{room}/messages?before=&limit=` | messages oldest → newest, `before` for older ones |
| POST | `/v1/rooms/{room}/send` | `{"body": "…", "txn": "<unique>"}` |
| POST | `/v1/rooms/{room}/voice?ms=` | raw audio (`audio/mp4`) as voice message |
| POST | `/v1/rooms/{room}/read` | `{"event": "<event id>"}` |
| GET | `/v1/media/{room}/{event}` | attachment, decrypted |
| GET | `/v1/wait?since=&s=` | waits until `version` > `since` (max 60 s) |
