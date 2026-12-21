package main

// Reminders: Claude gets a set_reminder tool. The server posts "!remind YYYY-MM-DD HH:MM text" into
// one fixed Matrix room through the mp02-gateway (the user's own Matrix session), where the maubot
// reminder bot (github.com/maubot/reminder) picks it up and reminds the user at that time. Claude
// never chooses the room: it is configured here (AGENT_REMINDER_ROOM).

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/anthropics/anthropic-sdk-go/v2"
)

const reminderTool = "set_reminder"

func reminderToolParam() anthropic.BetaToolUnionParam {
	return anthropic.BetaToolUnionParam{OfTool: &anthropic.BetaToolParam{
		Name: reminderTool,
		Description: anthropic.String("Set a reminder for the user: at the given time they get a message with the text. " +
			"Use it whenever they ask to be reminded of something. Work out the exact local date and time " +
			"(Europe/Amsterdam) from the date and time given with their question; if they give no time of day, " +
			"pick a sensible one (09:00 for a day, or ask). After it succeeds, confirm briefly with weekday, date and time."),
		InputSchema: anthropic.BetaToolInputSchemaParam{
			Properties: map[string]any{
				"when": map[string]any{"type": "string", "description": "Local time, format YYYY-MM-DD HH:MM (24 h), Europe/Amsterdam"},
				"text": map[string]any{"type": "string", "description": "What to remind them of, short, in their language, e.g. \"planten water geven\""},
			},
			Required: []string{"when", "text"},
		},
	}}
}

type reminderInput struct {
	When string `json:"when"`
	Text string `json:"text"`
}

// setReminder checks the input, posts the command and waits briefly for the bot's answer.
// The returned string goes back to Claude as the tool result.
func (a *asker) setReminder(ctx context.Context, raw any) (string, bool) {
	var in reminderInput
	b, _ := json.Marshal(raw)
	if err := json.Unmarshal(b, &in); err != nil {
		return "invalid input", true
	}
	at, err := time.ParseInLocation("2006-01-02 15:04", strings.TrimSpace(in.When), amsterdam)
	if err != nil {
		return "when must be YYYY-MM-DD HH:MM", true
	}
	now := time.Now()
	if !at.After(now) {
		return "that time has already passed", true
	}
	if at.After(now.AddDate(1, 0, 0)) {
		return "more than a year ahead; ask the user to pick an earlier time", true
	}
	text := strings.Join(strings.Fields(in.Text), " ")
	text = strings.TrimLeft(text, "!") // never a second bot command
	if r := []rune(text); len(r) > 200 {
		text = string(r[:200])
	}
	if text == "" {
		return "the reminder needs a text", true
	}
	if a.cfg.GWURL == "" || a.cfg.ReminderRoom == "" {
		return "reminders are not set up on this server; tell the user", true
	}
	body := fmt.Sprintf("!remind %s %s", at.Format("2006-01-02 15:04"), text)
	sentAt := time.Now()
	if err := a.gwSend(ctx, body); err != nil {
		fmt.Fprintln(os.Stderr, "reminder: send failed:", err)
		return "could not reach the reminder service; tell the user it did not work", true
	}
	// the bot answers "I'll remind you …" or "Sorry, …" within a second or two
	for i := 0; i < 8; i++ {
		time.Sleep(750 * time.Millisecond)
		replyID, reply, err := a.gwBotReply(ctx, sentAt)
		if err != nil || reply == "" {
			continue
		}
		// The bot's answer is a notice, but in an encrypted room the server cannot see that and counts
		// it as a notification. Marking the room read keeps the phone quiet until the reminder itself.
		a.gwMarkRead(ctx, replyID)
		if strings.HasPrefix(reply, "I'll") {
			return "reminder set for " + at.Format("Monday 2006-01-02 15:04") + ": " + text, false
		}
		return "the reminder bot refused: " + reply, true
	}
	return "sent to the reminder bot, but it did not confirm yet; tell the user it is probably set", false
}

func (a *asker) gw(ctx context.Context, method, path string, body any) (*http.Response, error) {
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, err := http.NewRequestWithContext(ctx, method, strings.TrimRight(a.cfg.GWURL, "/")+path, rd)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+a.cfg.GWToken)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	if res.StatusCode != 200 {
		res.Body.Close()
		return nil, fmt.Errorf("gateway %s %s: HTTP %d", method, path, res.StatusCode)
	}
	return res, nil
}

func (a *asker) gwSend(ctx context.Context, body string) error {
	res, err := a.gw(ctx, "POST", "/v1/rooms/"+url.PathEscape(a.cfg.ReminderRoom)+"/send",
		map[string]string{"body": body, "txn": "ask-" + newID()})
	if err != nil {
		return err
	}
	res.Body.Close()
	return nil
}

func (a *asker) gwMarkRead(ctx context.Context, eventID string) {
	res, err := a.gw(ctx, "POST", "/v1/rooms/"+url.PathEscape(a.cfg.ReminderRoom)+"/read", map[string]string{"event": eventID})
	if err != nil {
		fmt.Fprintln(os.Stderr, "reminder: mark read:", err)
		return
	}
	res.Body.Close()
}

// gwBotReply: the newest message in the room not sent by the user, after since (event id, text).
func (a *asker) gwBotReply(ctx context.Context, since time.Time) (string, string, error) {
	res, err := a.gw(ctx, "GET", "/v1/rooms/"+url.PathEscape(a.cfg.ReminderRoom)+"/messages?limit=5", nil)
	if err != nil {
		return "", "", err
	}
	defer res.Body.Close()
	var out struct {
		Messages []struct {
			ID   string `json:"id"`
			TS   int64  `json:"ts"`
			Own  bool   `json:"own"`
			Body string `json:"body"`
		} `json:"messages"`
	}
	if err := json.NewDecoder(io.LimitReader(res.Body, 1<<20)).Decode(&out); err != nil {
		return "", "", err
	}
	for _, m := range out.Messages { // oldest first: the first answer after our command
		if !m.Own && m.TS >= since.Add(-2*time.Second).UnixMilli() {
			return m.ID, strings.TrimSpace(m.Body), nil
		}
	}
	return "", "", errors.New("no reply yet")
}
