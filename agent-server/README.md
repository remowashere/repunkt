# repunkt-agent (server for the app "Ask")

Hold 1 on the MP02 home screen, ask a question out loud, read a short answer from Claude. The Anthropic
API key stays on this server; the phone gets a token of its own, which you can revoke here.

```
MP02 "Ask" ──HTTPS + token──> repunkt-agent ──> speech to text (OpenAI-compatible, e.g. faster-whisper)
                                              └─> Claude (Messages API, web search on)
```

- Answers are plain text for a 320x240 screen, short unless you ask for more.
- Questions and answers are not logged; usage counts and token totals per day are (`data/usage.json`),
  with a cap on questions per day.
- About you: `data/profile.txt`, a few lines sent with every question. Say "Remember that …" to add a line,
  "What do you know about me?" to hear it, "Forget the last one" to remove the last line. These are fixed
  phrases handled by the server (only the remembered sentence is tidied up by the model); Dutch phrases
  work too (see `profile.go`).
- Speech: `AGENT_STT_LANG` (e.g. `nl`; empty = detect). Names the recogniser mishears go in
  `AGENT_STT_HOTWORDS` (comma-separated) or `data/words.txt` (one per line); faster-whisper only.
- Language: Claude answers in the language you speak. The server's own messages are in English, or
  translated when the phone's `Accept-Language` has a table in `i18n.go` (Dutch for now).
- Reminders (optional): with `AGENT_GW_URL`, `AGENT_GW_TOKEN_FILE` and `AGENT_REMINDER_ROOM` set, Claude gets a
  `set_reminder` tool. The server posts `!remind YYYY-MM-DD HH:MM text` through the repunkt gateway into that one
  Matrix room, where the maubot reminder bot reminds you at that time.
- Home control (optional): with `AGENT_HOMEY_URL` (Homey's local address) and `AGENT_HOMEY_KEY_FILE`, Claude
  gets `home_status` (lights, sockets, locks, alarms and flows, with their state) and `home_propose`. A proposal
  never runs by itself: the server keeps it for a minute under a random id and writes the text to confirm from
  the device names; the Ask app shows it and only Dot (`POST /v1/home/confirm`) carries it out, once. Back,
  leaving the app or a minute without a press drops it. Only on/off/dim (lights, sockets), lock/unlock (locks),
  arm/disarm/night mode (alarms) and starting flows are possible, whatever the Homey key allows (`homey.go`).
- Conversations are kept in `data/convs/` for 30 days after the last question, so a follow-up can come later.
- Claude's server-side fallback (`fallbacks: "default"`) re-serves a request that a safety classifier
  declines.

## Setup
```bash
cd agent-server
go build -o repunkt-agent .
mkdir -m 700 -p data
export AGENT_ANTHROPIC_KEY_FILE=$PWD/anthropic.key AGENT_DATA=$PWD/data AGENT_STT_URL=http://localhost:8000
./repunkt-agent ask "Hoe laat gaat de zon onder?"   # one question from the command line
./repunkt-agent token mp02                          # a token for the phone (shown once)
./repunkt-agent serve                               # listens on :8173 (AGENT_LISTEN)
```

## Phone
Put `Download/mp02_ask.txt` on the phone with `url=https://…` and `token=…` (and `cf_id=`/`cf_secret=`
when Cloudflare Access sits in front). The app reads it once and deletes it.

## API
| Method | Path | |
|---|---|---|
| POST | `/v1/ask?conv=` | audio (`audio/mp4`) or `{"text": "…"}` → `{"conv", "question", "answer", "turns"}` |
| GET | `/v1/convs` | saved conversations, newest first |
| GET / DELETE | `/v1/convs/{id}` | one conversation's questions and answers / delete it |

## Environment
`ANTHROPIC_API_KEY` or `AGENT_ANTHROPIC_KEY_FILE`, `AGENT_DATA`, `AGENT_LISTEN`, `AGENT_MODEL`
(default `claude-opus-5-5`; `claude-haiku-5-5` is quicker and much cheaper for short questions), `AGENT_EFFORT` (default `low`), `AGENT_WEB_SEARCH` (`1`), `AGENT_SEARCH_TOOL`
(`basic` = web_search_20250305, quickest for short questions; `dynamic` = web_search_20260318),
`AGENT_SEARCH_MAX` (searches per question, default `2`), `AGENT_DAILY_LIMIT`
(`100`), `AGENT_STT_URL`, `AGENT_STT_KEY`, `AGENT_STT_MODEL`, `AGENT_STT_LOCAL`, `AGENT_IP_HEADER`.
