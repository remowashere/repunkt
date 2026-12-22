// repunkt-agent: the server behind the MP02 app "Ask". Hold 1 on the home screen, speak a question,
// get a short answer from Claude. The Anthropic API key stays here; the phone has a token of its own.
package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
	_ "time/tzdata"

	"github.com/anthropics/anthropic-sdk-go/v2"
)

type config struct {
	Listen      string
	DataDir     string
	APIKey      string
	Model       string
	Effort      string
	WebSearch   bool
	SearchTool  string // "basic" (web_search_20250305) or "dynamic" (web_search_20260318)
	SearchMax   int    // searches per question
	DailyLimit  int    // questions per day
	IPHeader    string
	STTURL      string
	STTKey      string
	STTModel    string
	STTLocal    bool
	STTLang     string // AGENT_STT_LANG, e.g. "nl"; empty = detect
	STTHotwords string // AGENT_STT_HOTWORDS, comma-separated; data/words.txt adds more

	// reminders through the mp02-gateway and the maubot reminder bot (empty = off)
	GWURL        string
	GWToken      string
	ReminderRoom string

	// home control through Homey's local API (empty = off); every action needs a confirm from the phone
	HomeyURL string
	HomeyKey string
}

var amsterdam, _ = time.LoadLocation("Europe/Amsterdam")

func env(k, def string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return def
}

func loadConfig() config {
	c := config{
		Listen:      env("AGENT_LISTEN", ":8173"),
		DataDir:     env("AGENT_DATA", "data"),
		APIKey:      os.Getenv("ANTHROPIC_API_KEY"),
		Model:       env("AGENT_MODEL", "claude-opus-5-5"),
		Effort:      env("AGENT_EFFORT", "low"),
		WebSearch:   env("AGENT_WEB_SEARCH", "1") == "1",
		IPHeader:    os.Getenv("AGENT_IP_HEADER"),
		STTURL:      os.Getenv("AGENT_STT_URL"),
		STTKey:      os.Getenv("AGENT_STT_KEY"),
		STTModel:    os.Getenv("AGENT_STT_MODEL"),
		STTLocal:    os.Getenv("AGENT_STT_LOCAL") == "1",
		STTLang:     os.Getenv("AGENT_STT_LANG"),
		STTHotwords: os.Getenv("AGENT_STT_HOTWORDS"),

		GWURL:        os.Getenv("AGENT_GW_URL"),
		GWToken:      os.Getenv("AGENT_GW_TOKEN"),
		ReminderRoom: os.Getenv("AGENT_REMINDER_ROOM"),

		HomeyURL: os.Getenv("AGENT_HOMEY_URL"),
		HomeyKey: os.Getenv("AGENT_HOMEY_KEY"),
	}
	c.DailyLimit, _ = strconv.Atoi(env("AGENT_DAILY_LIMIT", "100"))
	c.SearchTool = env("AGENT_SEARCH_TOOL", "basic")
	c.SearchMax, _ = strconv.Atoi(env("AGENT_SEARCH_MAX", "2"))
	if f := os.Getenv("AGENT_ANTHROPIC_KEY_FILE"); c.APIKey == "" && f != "" {
		if b, err := os.ReadFile(f); err == nil {
			c.APIKey = strings.TrimSpace(string(b))
		}
	}
	if f := os.Getenv("AGENT_GW_TOKEN_FILE"); c.GWToken == "" && f != "" {
		if b, err := os.ReadFile(f); err == nil {
			c.GWToken = strings.TrimSpace(string(b))
		}
	}
	if f := os.Getenv("AGENT_HOMEY_KEY_FILE"); c.HomeyKey == "" && f != "" {
		if b, err := os.ReadFile(f); err == nil {
			c.HomeyKey = strings.TrimSpace(string(b))
		}
	}
	return c
}

func (c config) tokensPath() string { return filepath.Join(c.DataDir, "phone-tokens") }
func (c config) usagePath() string  { return filepath.Join(c.DataDir, "usage.json") }

func main() {
	c := loadConfig()
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: repunkt-agent serve | token [label] | ask <question>")
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "serve":
		err = serve(c)
	case "token":
		err = newToken(c, os.Args[2:])
	case "ask": // try a question from the command line
		if c.APIKey == "" {
			err = errors.New("no API key (ANTHROPIC_API_KEY or AGENT_ANTHROPIC_KEY_FILE)")
			break
		}
		var a answer
		var u usage
		t0 := time.Now()
		a, u, err = newAsker(c, nil).ask(context.Background(), "", strings.Join(os.Args[2:], " "), "en")
		if err == nil {
			fmt.Println(a.Answer)
			fmt.Fprintf(os.Stderr, "(%.1fs, %d in, %d out, %d searches)\n", time.Since(t0).Seconds(), u.In, u.Out, u.Searches)
		}
	default:
		err = fmt.Errorf("unknown command %q", os.Args[1])
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "error:", err)
		os.Exit(1)
	}
}

// --- phone tokens (same scheme as repunkt-bunq: only a hash is stored)

func newToken(c config, args []string) error {
	label := "mp02"
	if len(args) > 0 {
		label = strings.Join(args, "-")
	}
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return err
	}
	tok := hex.EncodeToString(raw)
	sum := sha256.Sum256([]byte(tok))
	if err := os.MkdirAll(c.DataDir, 0o700); err != nil {
		return err
	}
	f, err := os.OpenFile(c.tokensPath(), os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	defer f.Close()
	if _, err := fmt.Fprintf(f, "%s %s\n", label, hex.EncodeToString(sum[:])); err != nil {
		return err
	}
	fmt.Println(tok)
	fmt.Fprintln(os.Stderr, "token for", label, "(shown once; revoke by deleting its line in", c.tokensPath()+")")
	return nil
}

func tokenOK(c config, tok string) bool {
	if tok == "" {
		return false
	}
	b, err := os.ReadFile(c.tokensPath())
	if err != nil {
		return false
	}
	sum := sha256.Sum256([]byte(tok))
	want := []byte(hex.EncodeToString(sum[:]))
	ok := false
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Fields(line)
		if len(f) == 2 && subtle.ConstantTimeCompare([]byte(f[1]), want) == 1 {
			ok = true
		}
	}
	return ok
}

// --- usage per day: a cap on questions, and the tokens for the record

type usage struct {
	In, Out, Searches, Reminders int64
}

type dayUsage struct {
	Questions int   `json:"questions"`
	In        int64 `json:"input_tokens"`
	Out       int64 `json:"output_tokens"`
	Searches  int64 `json:"searches"`
}

type server struct {
	cfg   config
	ask   *asker
	store *store
	useMu sync.Mutex
}

func (s *server) loadUsage() map[string]dayUsage {
	m := map[string]dayUsage{}
	if b, err := os.ReadFile(s.cfg.usagePath()); err == nil {
		_ = json.Unmarshal(b, &m)
	}
	return m
}

func (s *server) saveUsage(m map[string]dayUsage) {
	cut := time.Now().In(amsterdam).AddDate(0, 0, -90).Format("2006-01-02")
	for d := range m {
		if d < cut {
			delete(m, d)
		}
	}
	b, _ := json.MarshalIndent(m, "", " ")
	tmp := s.cfg.usagePath() + ".tmp"
	if os.WriteFile(tmp, b, 0o600) == nil {
		_ = os.Rename(tmp, s.cfg.usagePath())
	}
}

// reserve counts a question against today's limit; false when the limit is reached.
func (s *server) reserve() bool {
	s.useMu.Lock()
	defer s.useMu.Unlock()
	day := time.Now().In(amsterdam).Format("2006-01-02")
	m := s.loadUsage()
	d := m[day]
	if s.cfg.DailyLimit > 0 && d.Questions >= s.cfg.DailyLimit {
		return false
	}
	d.Questions++
	m[day] = d
	s.saveUsage(m)
	return true
}

func (s *server) record(u usage) {
	s.useMu.Lock()
	defer s.useMu.Unlock()
	day := time.Now().In(amsterdam).Format("2006-01-02")
	m := s.loadUsage()
	d := m[day]
	d.In += u.In
	d.Out += u.Out
	d.Searches += u.Searches
	m[day] = d
	s.saveUsage(m)
}

// --- HTTP

func serve(c config) error {
	if c.APIKey == "" {
		return errors.New("no API key (ANTHROPIC_API_KEY or AGENT_ANTHROPIC_KEY_FILE)")
	}
	if err := os.MkdirAll(c.DataDir, 0o700); err != nil {
		return err
	}
	st, err := newStore(c.DataDir)
	if err != nil {
		return err
	}
	s := &server{cfg: c, ask: newAsker(c, st), store: st}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/health", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, 200, map[string]any{"ok": true}) })
	mux.HandleFunc("POST /v1/ask", s.auth(s.hAsk))
	mux.HandleFunc("GET /v1/convs", s.auth(func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{"convs": s.store.list()})
	}))
	mux.HandleFunc("GET /v1/convs/{id}", s.auth(s.hConv))
	mux.HandleFunc("DELETE /v1/convs/{id}", s.auth(func(w http.ResponseWriter, r *http.Request) {
		if err := s.store.remove(r.PathValue("id")); err != nil {
			writeErr(w, 400, "bad id")
			return
		}
		writeJSON(w, 200, map[string]any{"ok": true})
	}))
	mux.HandleFunc("POST /v1/home/confirm", s.auth(s.hHomeConfirm))
	mux.HandleFunc("POST /v1/home/cancel", s.auth(func(w http.ResponseWriter, r *http.Request) {
		var in struct {
			ID string `json:"id"`
		}
		_ = json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&in)
		if s.ask.home != nil {
			s.ask.home.cancel(in.ID)
		}
		writeJSON(w, 200, map[string]any{"ok": true})
	}))
	srv := &http.Server{Addr: c.Listen, Handler: mux, ReadHeaderTimeout: 10 * time.Second}
	fmt.Fprintf(os.Stderr, "repunkt-agent listening on %s (%s, effort %s, web search %v, %d questions/day, homey %v)\n",
		c.Listen, c.Model, c.Effort, c.WebSearch, c.DailyLimit, s.ask.home != nil)
	return srv.ListenAndServe()
}

// hAsk: audio (audio/mp4, …) or JSON {"text": "..."}; ?conv=<id> continues a conversation.
func (s *server) hAsk(w http.ResponseWriter, r *http.Request) {
	ct := r.Header.Get("Content-Type")
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 4<<20))
	if err != nil {
		writeErr(w, 413, "too large")
		return
	}
	var question string
	t0 := time.Now()
	if strings.HasPrefix(ct, "application/json") {
		var in struct {
			Text string `json:"text"`
		}
		if json.Unmarshal(body, &in) != nil {
			writeErr(w, 400, "bad request")
			return
		}
		question = strings.TrimSpace(in.Text)
	} else {
		ctx, cancel := context.WithTimeout(r.Context(), 90*time.Second)
		question, err = s.transcribe(ctx, body, ct)
		cancel()
		if err != nil {
			fmt.Fprintln(os.Stderr, "transcribe:", err)
			writeErr(w, 502, tr(language(r), "Speech not understood (speech service unreachable)"))
			return
		}
	}
	if len([]rune(question)) < 2 {
		writeErr(w, 422, tr(language(r), "Heard nothing. Hold 1 while you speak."))
		return
	}
	if len([]rune(question)) > 2000 {
		question = string([]rune(question)[:2000])
	}
	// "remember that …", "what do you know about me", "forget the last one": the profile, without Claude
	tidy := func(f string) string {
		ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
		defer cancel()
		return s.ask.tidy(ctx, f)
	}
	if reply, ok, err := profileCommand(s.cfg, question, tidy); ok {
		if err != nil {
			fmt.Fprintln(os.Stderr, "profile:", err)
			writeErr(w, 500, tr(language(r), "Could not save it"))
			return
		}
		conv := r.URL.Query().Get("conv")
		if s.store.load(conv) == nil {
			conv = ""
		}
		fmt.Fprintln(os.Stderr, "profile command")
		writeJSON(w, 200, answer{Conv: conv, Question: question, Answer: reply})
		return
	}
	if !s.reserve() {
		writeErr(w, 429, tr(language(r), "Daily limit reached"))
		return
	}
	tSTT := time.Since(t0)
	ctx, cancel := context.WithTimeout(r.Context(), 150*time.Second)
	defer cancel()
	a, u, err := s.ask.ask(ctx, r.URL.Query().Get("conv"), question, language(r))
	s.record(u)
	if errors.Is(err, errFull) {
		writeErr(w, 409, tr(language(r), "This conversation is full. Start a new question."))
		return
	}
	if err != nil {
		var apiErr *anthropic.Error
		if errors.As(err, &apiErr) {
			fmt.Fprintln(os.Stderr, "claude: HTTP", apiErr.StatusCode, apiErr.Error())
			switch apiErr.StatusCode {
			case 429, 529:
				writeErr(w, 503, tr(language(r), "Claude is busy. Try again in a moment."))
			default:
				writeErr(w, 502, tr(language(r), "Claude returned an error"))
			}
			return
		}
		fmt.Fprintln(os.Stderr, "claude:", err)
		writeErr(w, 502, tr(language(r), "Claude unreachable"))
		return
	}
	// timings and counts only, never the question itself
	fmt.Fprintf(os.Stderr, "asked: speech %.1fs, claude %.1fs (%d in, %d out, %d searches, %d reminders)\n",
		tSTT.Seconds(), time.Since(t0).Seconds()-tSTT.Seconds(), u.In, u.Out, u.Searches, u.Reminders)
	writeJSON(w, 200, a)
}

var (
	failMu sync.Mutex
	fails  = map[string][]time.Time{}
)

func (s *server) clientIP(r *http.Request) string {
	if s.cfg.IPHeader != "" {
		if ip := strings.TrimSpace(r.Header.Get(s.cfg.IPHeader)); ip != "" {
			return ip
		}
	}
	if i := strings.LastIndex(r.RemoteAddr, ":"); i > 0 {
		return r.RemoteAddr[:i]
	}
	return r.RemoteAddr
}

// auth: bearer token, and at most 5 failed attempts per IP per 15 minutes.
func (s *server) auth(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		ip := s.clientIP(r)
		failMu.Lock()
		recent := fails[ip][:0]
		for _, t := range fails[ip] {
			if time.Since(t) < 15*time.Minute {
				recent = append(recent, t)
			}
		}
		fails[ip] = recent
		blocked := len(recent) >= 5
		failMu.Unlock()
		if blocked {
			writeErr(w, 429, "too many failed attempts")
			return
		}
		if !tokenOK(s.cfg, strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")) {
			failMu.Lock()
			fails[ip] = append(fails[ip], time.Now())
			failMu.Unlock()
			fmt.Fprintln(os.Stderr, "rejected: invalid token from", ip)
			writeErr(w, 401, "no access")
			return
		}
		h(w, r)
	}
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]string{"error": msg})
}

// hConv: one conversation as shown on the phone: the questions and answers, without the API messages.
func (s *server) hConv(w http.ResponseWriter, r *http.Request) {
	c := s.store.load(r.PathValue("id"))
	if c == nil {
		writeErr(w, 404, tr(language(r), "Conversation not found (older than 30 days or deleted)"))
		return
	}
	type shown struct {
		Q  string    `json:"q"`
		A  string    `json:"a"`
		At time.Time `json:"at"`
	}
	out := make([]shown, len(c.Turns))
	for i, t := range c.Turns {
		out[i] = shown{t.Q, t.A, t.At}
	}
	writeJSON(w, 200, map[string]any{"id": c.ID, "turns": out})
}

// hHomeConfirm: {"id": "..."} from the phone after the user pressed Punkt on a proposal; runs it once.
func (s *server) hHomeConfirm(w http.ResponseWriter, r *http.Request) {
	var in struct {
		ID string `json:"id"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4096)).Decode(&in); err != nil || in.ID == "" {
		writeErr(w, 400, "bad request")
		return
	}
	if s.ask.home == nil {
		writeErr(w, 404, tr(language(r), "Home control is not set up on this server."))
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	res, err := s.ask.home.confirm(ctx, in.ID)
	if err != nil {
		writeErr(w, 410, tr(language(r), "This proposal has expired. Ask again."))
		return
	}
	fmt.Fprintf(os.Stderr, "home: confirmed %s\n%s\n", in.ID[:6], res)
	writeJSON(w, 200, map[string]any{"result": res})
}
