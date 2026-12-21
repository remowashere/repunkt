# Bunq Server (`repunkt-bunq`, server for the app "Bunq")

Built for bunq only: it talks to the bunq API and nothing else.

`Bunq` shows the balances and transactions of your own bunq accounts on the MP02, and can transfer
money (typed or dictated). The bunq API key
never goes to the phone: this small server holds it and offers the phone a tiny JSON API with a token
of its own, which you can revoke here.

```
MP02 "Bunq" ──HTTPS + token──> repunkt-bunq ──bunq API (signed)──> bunq
```

## Payments
Off unless `BANK_PAYMENTS=1`; reading keeps working with it off (an emergency switch). The rules are on
the server, not in the app:

- Every transfer needs a PIN (`./repunkt-bunq pin`, reads it from stdin; stored as PBKDF2). A wrong PIN
  gives 422; 3 wrong in an hour blocks transfers for an hour (423).
- To one of your own accounts: paid at once, not counted against the limit.
- To a known payee (someone your bunq accounts exchanged money with) within the daily limit
  (`BANK_DAILY_LIMIT` euro, default 1000, per day in Europe/Amsterdam): paid at once.
- Anything else (a new account number, or over the limit): a **draft payment**, which you approve in the
  bunq app.
- Only current and joint accounts pay. The phone sends a random idempotency key per transfer, kept in
  `data/ledger.json` and passed to bunq, so retrying after a lost connection never pays twice.
- Payees are listed per account holder (`?from=<account>`), and you can give a known payee your own
  name (`data/labels.json`), useful when the bank only has "J. Smith" for several people.

Dictation: the app records up to 30 s and posts it to `/v1/dictate`; the server sends it to an
OpenAI-compatible transcription endpoint (`BANK_STT_URL`, e.g. a local faster-whisper server) and parses
the text. Dictation only fills in the form; paying still needs the PIN.

## Setup
```bash
cd bunq-server
go build -o repunkt-bunq .
mkdir -m 700 -p data
# your bunq API key (bunq app → Profile → Security & Settings → Developers → API keys)
pbpaste > data/bunq.key && chmod 600 data/bunq.key

export BANK_BUNQ_KEY_FILE=$PWD/data/bunq.key BANK_DATA=$PWD/data
./repunkt-bunq check            # connect once and list the accounts
./repunkt-bunq token mp02       # a token for the phone (shown once)
./repunkt-bunq serve            # listens on :8172 (BANK_LISTEN)
```

The first connection registers this server with bunq, and bunq ties the API key to the public IP it
came from. Run `check` from the machine (or network) the server will run on.

## Docker
`Dockerfile` and `compose.example.yaml` are in this folder. The image runs as uid 65532, so give that user the
data folder and the key file (`sudo chown -R 65532 data bunq.key`). Run `check` once inside the container
(`docker compose run --rm repunkt-bunq check`) before `up -d`.

## Phone
Put `Download/mp02_bunq.txt` on the phone with `url=https://…` and `token=…` (and `cf_id=`/`cf_secret=`
when Cloudflare Access sits in front). The app reads it once and deletes it.
For testing against a server on your computer: `adb reverse tcp:8172 tcp:8172` and `url=http://localhost:8172`.

## API
| Method | Path | |
|---|---|---|
| GET | `/v1/accounts` | active accounts: id, kind, name, iban, balance |
| GET | `/v1/accounts/{id}/tx?before=` | 20 transactions per page, newest first |
| POST | `/v1/parse` | `{"text": "…", "from": id}` → proposed transfer (amount, IBAN with checked digits, name, description); never pays |
| POST | `/v1/dictate?from=` | audio (audio/mp4) → the same proposal, plus the recognised text; never pays |
| GET | `/v1/payees?from=` | known payees of that account's holder, plus your own accounts |
| POST | `/v1/payees/label` | `{"iban": "…", "name": "…"}`: your own name for a known payee (empty: remove) |
| POST | `/v1/transfer` | `{"from", "iban", "name", "amount", "description", "pin", "idem"}` → paid or draft |

## Environment
`BANK_BUNQ_KEY` or `BANK_BUNQ_KEY_FILE`, `BANK_DATA` (default `data`), `BANK_LISTEN` (default `:8172`),
`BANK_BUNQ_BASE` (`production`, `sandbox` or a URL), `BANK_IP_HEADER` (e.g. `CF-Connecting-IP`, only behind a proxy that sets it),
`BANK_PAYMENTS` (`1` = on), `BANK_DAILY_LIMIT` (euro), `BANK_STT_URL`, `BANK_STT_KEY`, `BANK_STT_MODEL`,
`BANK_STT_LOCAL` (`1` = also send faster-whisper's hotwords and VAD options).

Revoke a phone token by deleting its line in `data/phone-tokens`. Revoke the bunq key in the bunq app.
