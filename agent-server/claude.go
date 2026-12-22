package main

// Asking Claude: a conversation per "hold 1" on the home screen, kept on disk (store.go) so a follow-up
// can come later. Answers are plain text for a 320x240 screen.

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/anthropics/anthropic-sdk-go/v2"
	"github.com/anthropics/anthropic-sdk-go/v2/option"
)

const systemPrompt = `You are a voice assistant on a small keypad phone (Punkt MP02) with a 320x240 screen and no touch.
The user speaks a question; it reaches you as text from speech recognition, so expect misheard words and
read them generously. Answer in the language of the question (usually Dutch).

How to answer:
- Short: two to five sentences, the answer first.
- Tone: follow what the user says about themselves below (style, humour); never at the cost of being correct. Longer only when the user asks for detail or steps.
- Plain text only: no markdown, no headings, no tables, no bold, no links or URLs. Short lines read best.
- Lists only when they help (steps, a few options), as lines starting with "- ".
- Use web search for anything current or local: weather, news, opening hours, prices, events, sports,
  timetables, and anything after your knowledge. Do not mention that you searched.
- If the question is unclear, give your best reading of it and answer that, rather than only asking back.
- You cannot act on the phone, read the user's files or messages, or reach any device; say so if asked.`

type asker struct {
	client anthropic.Client
	cfg    config
	store  *store // nil: nothing is kept (command-line test)
	home   *homey // nil: no home control
}

func newAsker(cfg config, st *store) *asker {
	return &asker{client: anthropic.NewClient(option.WithAPIKey(cfg.APIKey)), cfg: cfg, store: st, home: newHomey(cfg.HomeyURL, cfg.HomeyKey)}
}

type answer struct {
	Conv     string `json:"conv"`
	Question string `json:"question"`
	Answer   string `json:"answer"`
	Turns    int    `json:"turns"`
	Searched int    `json:"searched,omitempty"`
	// a home-control proposal the user has to confirm on the phone
	Confirm *confirmView `json:"confirm,omitempty"`
}

const homePrompt = `Despite the line above about devices: you can see and control the user's home through Homey with the tools home_status and home_propose:
lights, sockets, door locks, alarms and Homey flows. You never carry anything out yourself: home_propose only puts a
proposal on the phone, and the user confirms it with a key press. So for "open the back door" or "garden lights on":
check home_status, then propose; if it is unclear which device is meant, ask (name the candidates and their rooms).
Never say an action is done; say what they are about to confirm.`

func newID() string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// profile: a few lines about the user, written by them (data/profile.txt), sent with every question.
func (a *asker) profile() string {
	return strings.Join(readProfileLines(a.cfg), "\n")
}

var errFull = errors.New("conversation full")

func (a *asker) ask(ctx context.Context, convID, question, lang string) (answer, usage, error) {
	var c *storedConv
	if a.store != nil && convID != "" {
		c = a.store.load(convID)
	}
	if c == nil {
		c = &storedConv{ID: newID(), Created: time.Now()}
	}
	if len(c.Turns) >= maxTurns {
		return answer{}, usage{}, errFull
	}
	now := time.Now().In(amsterdam)
	// The date and time go with the question, not in the system prompt, so the prompt stays the same.
	text := fmt.Sprintf("[%s, %s] %s", now.Weekday(), now.Format("2006-01-02 15:04"), question)
	userMsg, _ := json.Marshal(anthropic.NewBetaUserMessage(anthropic.NewBetaTextBlock(text)))

	// the history is sent as the exact JSON stored with each turn
	var msgs []json.RawMessage
	for _, t := range c.Turns {
		msgs = append(msgs, t.Msgs...)
	}
	msgs = append(msgs, userMsg)
	this := []json.RawMessage{userMsg}

	system := []anthropic.BetaTextBlockParam{{Text: systemPrompt}}
	if a.home != nil {
		system = append(system, anthropic.BetaTextBlockParam{Text: homePrompt})
	}
	if p := a.profile(); p != "" {
		system = append(system, anthropic.BetaTextBlockParam{Text: "About the user, in their own words (use it where it helps; " +
			"their location is the default for weather, times and \"near me\"):\n" + p})
	}
	params := anthropic.BetaMessageNewParams{
		Model:        anthropic.Model(a.cfg.Model),
		MaxTokens:    8000,
		System:       system,
		OutputConfig: anthropic.BetaOutputConfigParam{Effort: anthropic.BetaOutputConfigEffort(a.cfg.Effort)},
		// cache tools + system + history, so a follow-up question costs less
		CacheControl: anthropic.NewBetaCacheControlEphemeralParam(),
	}
	if !strings.Contains(a.cfg.Model, "haiku") {
		// a refusal by a safety classifier is re-served by Anthropic's recommended fallback model
		// (Haiku has no server-side fallback)
		params.Fallbacks = anthropic.BetaFallbacksParamOfDefault()
		params.Betas = []anthropic.AnthropicBeta{anthropic.AnthropicBetaServerSideFallback2026_07_01}
	}
	if a.cfg.WebSearch {
		loc := anthropic.BetaUserLocationParam{Country: anthropic.String("NL"), Timezone: anthropic.String("Europe/Amsterdam")}
		max := anthropic.Int(int64(a.cfg.SearchMax))
		if a.cfg.SearchTool == "dynamic" {
			// web_search_20260318: Claude filters results with code before reading them (fewer tokens, more steps)
			params.Tools = []anthropic.BetaToolUnionParam{{OfWebSearchTool20260318: &anthropic.BetaWebSearchTool20260318Param{MaxUses: max, UserLocation: loc}}}
		} else {
			// web_search_20250305: results go straight to Claude, one step per search (quicker for short questions)
			params.Tools = []anthropic.BetaToolUnionParam{{OfWebSearchTool20250305: &anthropic.BetaWebSearchTool20250305Param{MaxUses: max, UserLocation: loc}}}
		}
	}
	if a.cfg.GWURL != "" && a.cfg.ReminderRoom != "" {
		params.Tools = append(params.Tools, reminderToolParam())
	}
	if a.home != nil {
		params.Tools = append(params.Tools, homeToolParams()...)
	}
	var prop *proposal

	var u usage
	var parts []string
	var resp *anthropic.BetaMessage
	for round := 0; ; round++ {
		var err error
		resp, err = a.client.Beta.Messages.New(ctx, params, option.WithJSONSet("messages", msgs))
		if err != nil {
			return answer{}, u, err
		}
		u.In += resp.Usage.InputTokens + resp.Usage.CacheReadInputTokens + resp.Usage.CacheCreationInputTokens
		u.Out += resp.Usage.OutputTokens
		u.Searches += resp.Usage.ServerToolUse.WebSearchRequests
		reply, err := json.Marshal(resp.ToParam())
		if err != nil {
			return answer{}, u, err
		}
		msgs = append(msgs, reply)
		this = append(this, reply)
		var results []anthropic.BetaContentBlockParamUnion
		for _, b := range resp.Content {
			switch t := b.AsAny().(type) {
			case anthropic.BetaTextBlock:
				parts = append(parts, t.Text)
			case anthropic.BetaToolUseBlock:
				out, isErr := "unknown tool", true
				switch {
				case t.Name == reminderTool:
					out, isErr = a.setReminder(ctx, t.Input)
					u.Reminders++
				case t.Name == homeStatusTool && a.home != nil:
					out, isErr = a.home.status(ctx)
				case t.Name == homeProposeTool && a.home != nil:
					var p *proposal
					p, out, isErr = a.home.propose(ctx, t.Input)
					if p != nil {
						if prop != nil {
							a.home.cancel(prop.ID) // only the latest proposal stands
						}
						prop = p
					}
				}
				results = append(results, anthropic.NewBetaToolResultBlock(t.ID, out, isErr))
			}
		}
		if resp.StopReason == anthropic.BetaStopReasonToolUse && len(results) > 0 && round < 4 {
			// our own tool ran: its results go back as the next user message, and Claude continues
			res, _ := json.Marshal(anthropic.NewBetaUserMessage(results...))
			msgs = append(msgs, res)
			this = append(this, res)
			parts = nil // the text before the tool call is a preamble; the answer comes after
			continue
		}
		// pause_turn: the server-side search loop wants another round; the paused reply stays in the
		// history unchanged and the API resumes it
		if resp.StopReason != anthropic.BetaStopReasonPauseTurn || round >= 4 {
			break
		}
	}
	out := clean(strings.Join(parts, ""))
	switch {
	case resp.StopReason == anthropic.BetaStopReasonRefusal:
		out = tr(lang, "I can't answer that.")
	case resp.StopReason == anthropic.BetaStopReasonPauseTurn:
		out += "\n" + tr(lang, "(Searching took too long; the answer may be incomplete.)")
	case out == "":
		out = tr(lang, "No answer received. Please try again.")
	}

	// only a finished turn goes into the conversation (a paused one, or one stuck on a tool call,
	// cannot be continued later)
	if resp.StopReason != anthropic.BetaStopReasonPauseTurn && resp.StopReason != anthropic.BetaStopReasonToolUse {
		c.Turns = append(c.Turns, turn{Q: question, A: out, At: time.Now(), Msgs: this})
		c.Updated = time.Now()
		if a.store != nil {
			if err := a.store.save(c); err != nil {
				fmt.Fprintln(os.Stderr, "save conversation:", err)
			}
		}
	}
	ans := answer{Conv: c.ID, Question: question, Answer: out, Turns: len(c.Turns), Searched: int(u.Searches)}
	if prop != nil {
		ans.Confirm = &confirmView{ID: prop.ID, Text: prop.Text, Expires: int(time.Until(prop.Expires).Seconds())}
	}
	return ans, u, nil
}

// clean strips markdown the model may still write, for a plain-text screen.
func clean(s string) string {
	r := strings.NewReplacer("**", "", "__", "", "`", "", "### ", "", "## ", "", "# ", "")
	lines := strings.Split(r.Replace(s), "\n")
	var out []string
	blank := false
	for _, l := range lines {
		l = strings.TrimRight(l, " \t")
		if strings.HasPrefix(strings.TrimSpace(l), "* ") {
			l = "- " + strings.TrimPrefix(strings.TrimSpace(l), "* ")
		}
		if l == "" {
			if blank || len(out) == 0 {
				continue
			}
			blank = true
		} else {
			blank = false
		}
		out = append(out, l)
	}
	return strings.TrimSpace(strings.Join(out, "\n"))
}

// tidy turns a spoken "remember" sentence into one clean line for the profile ("that I'm a
// vegetarian" -> "I am a vegetarian."). On any error the sentence is kept as it was.
func (a *asker) tidy(ctx context.Context, fact string) string {
	resp, err := a.client.Beta.Messages.New(ctx, anthropic.BetaMessageNewParams{
		Model:     anthropic.Model(a.cfg.Model),
		MaxTokens: 300,
		System: []anthropic.BetaTextBlockParam{{Text: "Rewrite what the user asked you to remember as one short, correct sentence " +
			"in the same language, in the first person from the user's point of view (\"I am a vegetarian.\", " +
			"\"My car is a Volvo.\"). Keep every fact, add nothing. Output only the sentence."}},
		OutputConfig: anthropic.BetaOutputConfigParam{Effort: anthropic.BetaOutputConfigEffortLow},
		Messages:     []anthropic.BetaMessageParam{anthropic.NewBetaUserMessage(anthropic.NewBetaTextBlock(fact))},
	})
	if err != nil || resp.StopReason == anthropic.BetaStopReasonRefusal {
		return fact
	}
	var out string
	for _, b := range resp.Content {
		if t, ok := b.AsAny().(anthropic.BetaTextBlock); ok {
			out += t.Text
		}
	}
	out = strings.TrimSpace(strings.Trim(strings.TrimSpace(out), "\""))
	if out == "" || strings.Contains(out, "\n") || len([]rune(out)) > 250 {
		return fact
	}
	return out
}
