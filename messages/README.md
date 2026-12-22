# Messages

SMS for the Punkt MP02, in the keypad-menu style of repunkt's other apps, built to be the phone's **default SMS app**.
Plain Android API plus repunkt's own `ui/` layer; no Gradle. MIT.

## What it does

- **Conversations**, newest first: contact name (looked up from the address book), last message, and on the right the
  unread count or the time. Conversations are read straight from the system SMS store, so existing messages show up.
- **Conversation**: bubbles, newest at the bottom; received on the left, sent on the right, with time and status
  (*sending …*, *not sent*, *delivered*). Opening it marks it read.
- **Write** at the bottom of the conversation, with the device's T9 keyboard. The status line shows the characters left
  in the current part and the number of SMS parts (160 per part, 70 with characters outside the GSM alphabet;
  long messages go as one multipart SMS).
- **New message**: type a name with the keypad letters (T9) or a number; matching contacts appear below.
- **Notifications** per conversation with sender and text, and the unread count for the launcher (the same
  `BADGE_COUNT_UPDATE` broadcast as Chat, which Bold counts).
- Takes `sms:` / `smsto:` links and shared text from other apps, and sends the call screen's "reply with a message".
- **MMS is not supported**: an incoming MMS only gives a notification; it is not downloaded.

## Keys

| Screen | Keys |
|---|---|
| Conversations | ▲▼ move, Punkt open, `*` new message, `#` options (call, delete), Call key calls, Back closes |
| Conversation | ▲▼ message by message, Punkt or ▼ past the newest = write, `#` options (send again, call, delete message, delete conversation), Call key calls, Back to the list |
| Writing | Punkt sends, ▲ on the first line or Back on an empty field = back to reading (Back otherwise deletes) |
| New message | digits type (T9 name or number), hold 0 = `+`, ▲▼ choose, Punkt open, Back deletes / leaves |

Deleting always asks first.

## Default SMS app

Only the default SMS app receives incoming SMS (`SMS_DELIVER`) and may write to the SMS store; Android then stores
nothing itself, so this app writes received messages to the inbox and sent ones to the outbox/sent box. While it is
not the default, the list shows **Make default SMS app** on top (opens Android's own dialog); sending still works then,
but Android stores the message and the sent/delivered status is not shown.

## Build

```
BUILD_TOOLS=36.0.0 JAVA_HOME=/opt/homebrew/opt/openjdk@17 bash messages/build.sh
adb install -r messages/build/messages.apk
```
