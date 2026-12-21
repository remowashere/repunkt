// repunkt-bunq: a small server between the MP02 app "Bunq" and bunq.
//
// The bunq API key stays on the server; the phone only gets its own token, which can be
// revoked here. It reads accounts, balances and transactions, and makes transfers under the
// rules in pay.go (off unless BANK_PAYMENTS=1).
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
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type config struct {
	Listen   string // BANK_LISTEN, default :8172
	DataDir  string // BANK_DATA, default ./data
	BunqKey  string // BANK_BUNQ_KEY, or BANK_BUNQ_KEY_FILE
	BunqBase string // BANK_BUNQ_BASE: "production" (default), "sandbox" or a URL
	IPHeader string // BANK_IP_HEADER, e.g. CF-Connecting-IP; only when a proxy sets it

	Payments   bool // BANK_PAYMENTS=1 turns transfers on (default off)
	DailyLimit int  // BANK_DAILY_LIMIT, euro paid directly to others per day (default 1000)

	// Dictation: an OpenAI-compatible transcription server (…/v1/audio/transcriptions)
	STTURL   string // BANK_STT_URL, empty = dictation off
	STTKey   string // BANK_STT_KEY
	STTModel string // BANK_STT_MODEL
	STTLocal bool   // BANK_STT_LOCAL=1: faster-whisper, also send hotwords and vad_filter
}

func loadConfig() config {
	c := config{
		Listen:   envOr("BANK_LISTEN", ":8172"),
		DataDir:  envOr("BANK_DATA", "data"),
		BunqKey:  os.Getenv("BANK_BUNQ_KEY"),
		BunqBase: envOr("BANK_BUNQ_BASE", "production"),
		IPHeader: os.Getenv("BANK_IP_HEADER"),
		Payments: os.Getenv("BANK_PAYMENTS") == "1",
		STTURL:   os.Getenv("BANK_STT_URL"),
		STTKey:   os.Getenv("BANK_STT_KEY"),
		STTModel: os.Getenv("BANK_STT_MODEL"),
		STTLocal: os.Getenv("BANK_STT_LOCAL") == "1",
	}
	c.DailyLimit, _ = strconv.Atoi(envOr("BANK_DAILY_LIMIT", "1000"))
	if c.BunqKey == "" {
		if f := os.Getenv("BANK_BUNQ_KEY_FILE"); f != "" {
			if b, err := os.ReadFile(f); err == nil {
				c.BunqKey = strings.TrimSpace(string(b))
			}
		}
	}
	switch c.BunqBase {
	case "production":
		c.BunqBase = bunqProduction
	case "sandbox":
		c.BunqBase = bunqSandbox
	}
	return c
}

func envOr(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func (c config) tokensPath() string { return filepath.Join(c.DataDir, "phone-tokens") }

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: repunkt-bunq check | token [label] | pin (reads the PIN from stdin) | parse <text> | serve")
		os.Exit(2)
	}
	c := loadConfig()
	if err := os.MkdirAll(c.DataDir, 0o700); err != nil {
		fatal(err)
	}
	var err error
	switch os.Args[1] {
	case "check":
		err = check(c)
	case "tx":
		err = checkTx(c, os.Args[2:])
	case "token":
		err = newToken(c, os.Args[2:])
	case "pin":
		var pin string
		_, _ = fmt.Fscanln(os.Stdin, &pin)
		if err = setPIN(c, strings.TrimSpace(pin)); err == nil {
			fmt.Fprintln(os.Stderr, "PIN set")
		}
	case "parse":
		p := parseTransfer(strings.Join(os.Args[2:], " "))
		out, _ := json.MarshalIndent(p, "", "  ")
		fmt.Println(string(out))
	case "serve":
		err = serve(c)
	default:
		err = fmt.Errorf("unknown command %q", os.Args[1])
	}
	if err != nil {
		fatal(err)
	}
}

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "error:", err)
	os.Exit(1)
}

// check: connect to bunq once and print the accounts (name, kind, balance), for testing on the server.
func check(c config) error {
	b, err := newBunq(c.BunqBase, c.BunqKey, c.DataDir)
	if err != nil {
		return err
	}
	accs, err := b.accounts()
	if err != nil {
		return err
	}
	fmt.Printf("bunq: %s (user %d), %d rekeningen\n", b.state.UserName, b.state.UserID, len(accs))
	holder := ""
	for _, a := range accs {
		if a.Holder != holder {
			holder = a.Holder
			fmt.Printf("%s%s\n", a.Holder, map[bool]string{true: " (eigen)"}[a.Own])
		}
		fmt.Printf("  %-10d %-15s %-6v %10s %s  %s\n", a.ID, a.Kind, a.Shared, a.Balance.Value, a.Balance.Currency, a.Name)
	}
	return nil
}

// checkTx: print how many transactions one account returns and the newest date (no amounts or names).
func checkTx(c config, args []string) error {
	if len(args) != 1 {
		return fmt.Errorf("usage: tx <account-id>")
	}
	id, err := strconv.ParseInt(args[0], 10, 64)
	if err != nil {
		return err
	}
	b, err := newBunq(c.BunqBase, c.BunqKey, c.DataDir)
	if err != nil {
		return err
	}
	txs, err := b.payments(id, 0)
	if err != nil {
		return err
	}
	fmt.Printf("%d transacties", len(txs))
	if len(txs) > 0 {
		fmt.Printf(", nieuwste %s, oudste op deze pagina %s, velden gevuld: tegenpartij=%v omschrijving=%v",
			txs[0].Date, txs[len(txs)-1].Date, txs[0].Counterpart != "", txs[0].Description != "")
		older, err := b.payments(id, txs[len(txs)-1].ID)
		if err == nil {
			fmt.Printf("; volgende pagina: %d", len(older))
		}
	}
	fmt.Println()
	return nil
}

// --- phone tokens: 32 random bytes, only the sha256 is kept ("label hash" per line)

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

// --- HTTP API

type server struct {
	cfg   config
	bunq  *bunq
	pc    payeeCache
	ps    payState
	payMu sync.Mutex
}

func serve(c config) error {
	b, err := newBunq(c.BunqBase, c.BunqKey, c.DataDir)
	if err != nil {
		return err
	}
	s := &server{cfg: c, bunq: b}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/health", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, 200, map[string]any{"ok": true}) })
	mux.HandleFunc("GET /v1/accounts", s.auth(s.hAccounts))
	mux.HandleFunc("GET /v1/accounts/{id}/tx", s.auth(s.hTx))
	mux.HandleFunc("POST /v1/parse", s.auth(s.hParse))
	mux.HandleFunc("POST /v1/dictate", s.auth(s.hDictate))
	mux.HandleFunc("GET /v1/payees", s.auth(s.hPayees))
	mux.HandleFunc("POST /v1/transfer", s.auth(s.hTransfer))
	mux.HandleFunc("POST /v1/payees/label", s.auth(s.hLabel))
	if c.Payments {
		go func() { _, _ = s.payees() }() // warm the payee list
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	srv := &http.Server{Addr: c.Listen, Handler: mux, ReadHeaderTimeout: 10 * time.Second}
	go func() {
		<-ctx.Done()
		sctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(sctx)
	}()
	mode := "read-only"
	if c.Payments {
		mode = fmt.Sprintf("payments on, daily limit %d euro", c.DailyLimit)
		if _, err := os.Stat(c.pinPath()); err != nil {
			mode += ", but NO PIN SET (run: pin)"
		}
	}
	fmt.Fprintln(os.Stderr, "repunkt-bunq listening on", c.Listen, "("+mode+")")
	if err := srv.ListenAndServe(); err != http.ErrServerClosed {
		return err
	}
	return nil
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
			writeErr(w, 429, tr(language(r), "too many failed attempts"))
			return
		}
		if !tokenOK(s.cfg, strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")) {
			failMu.Lock()
			fails[ip] = append(fails[ip], time.Now())
			failMu.Unlock()
			fmt.Fprintln(os.Stderr, "rejected: invalid token from", ip, r.URL.Path)
			writeErr(w, 401, tr(language(r), "no access"))
			return
		}
		h(w, r)
	}
}

func (s *server) hAccounts(w http.ResponseWriter, r *http.Request) {
	accs, err := s.bunq.accounts()
	if err != nil {
		fmt.Fprintln(os.Stderr, "accounts:", err)
		writeErr(w, 502, tr(language(r), "bunq not reachable"))
		return
	}
	for i := range accs {
		accs[i].CanPay = s.canPay(accs[i])
	}
	writeJSON(w, 200, map[string]any{"accounts": accs})
}

func (s *server) hTx(w http.ResponseWriter, r *http.Request) {
	id, err := strconv.ParseInt(r.PathValue("id"), 10, 64)
	if err != nil {
		writeErr(w, 400, tr(language(r), "bad account"))
		return
	}
	older, _ := strconv.ParseInt(r.URL.Query().Get("before"), 10, 64)
	// only accounts of this user: check against the list
	accs, err := s.bunq.accounts()
	if err != nil {
		writeErr(w, 502, tr(language(r), "bunq not reachable"))
		return
	}
	known := false
	for _, a := range accs {
		known = known || a.ID == id
	}
	if !known {
		writeErr(w, 404, tr(language(r), "unknown account"))
		return
	}
	txs, err := s.bunq.payments(id, older)
	if err != nil {
		fmt.Fprintln(os.Stderr, "payments:", err)
		writeErr(w, 502, tr(language(r), "bunq not reachable"))
		return
	}
	writeJSON(w, 200, map[string]any{"tx": txs})
}

// hParse turns dictated text into a proposed transfer. It never pays: the phone shows
// the result for the user to check and correct.
func (s *server) hParse(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Text string `json:"text"`
		From int64  `json:"from"` // the account paid from, to look among that holder's payees first
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in); err != nil {
		writeErr(w, 400, tr(language(r), "bad request"))
		return
	}
	p := parseTransfer(in.Text)
	if all, err := s.payees(); err == nil {
		matchAmong(&p, forHolder(all, s.holderOf(in.From)), all)
	}
	p.localize(language(r))
	writeJSON(w, 200, p)
}

// hDictate: raw audio in the body (Content-Type audio/…), a proposed transfer back. Never pays.
func (s *server) hDictate(w http.ResponseWriter, r *http.Request) {
	audio, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 8<<20))
	if err != nil || len(audio) == 0 {
		writeErr(w, 400, tr(language(r), "no audio"))
		return
	}
	all, _ := s.payees()
	from, _ := strconv.ParseInt(r.URL.Query().Get("from"), 10, 64)
	list := forHolder(all, s.holderOf(from))
	text, err := s.transcribe(r.Context(), audio, r.Header.Get("Content-Type"), hotwords(list))
	if err != nil {
		fmt.Fprintln(os.Stderr, "dictate:", err)
		writeErr(w, 502, tr(language(r), "transcription failed"))
		return
	}
	p := parseTransfer(text)
	p.Text = text
	matchAmong(&p, list, all)
	p.localize(language(r))
	writeJSON(w, 200, p)
}

// hPayees: ?from=<account> gives only the payees of that account's holder, plus your own accounts.
func (s *server) hPayees(w http.ResponseWriter, r *http.Request) {
	list, err := s.payees()
	if err != nil {
		fmt.Fprintln(os.Stderr, "payees:", err)
		writeErr(w, 502, tr(language(r), "bunq not reachable"))
		return
	}
	from, _ := strconv.ParseInt(r.URL.Query().Get("from"), 10, 64)
	writeJSON(w, 200, map[string]any{"payees": forHolder(list, s.holderOf(from))})
}

func (s *server) hTransfer(w http.ResponseWriter, r *http.Request) {
	var in transferRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 8192)).Decode(&in); err != nil {
		writeErr(w, 400, tr(language(r), "bad request"))
		return
	}
	res, err := s.transfer(in, language(r))
	if err != nil {
		var pe *payError
		if errors.As(err, &pe) {
			writeErr(w, pe.code, tr(language(r), pe.msg, pe.args...))
			return
		}
		writeErr(w, 500, err.Error())
		return
	}
	writeJSON(w, 200, res)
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

// hLabel: {"iban": "...", "name": "Anouk (bunq)"} gives a known payee your own name; empty name removes it.
func (s *server) hLabel(w http.ResponseWriter, r *http.Request) {
	var in struct {
		IBAN string `json:"iban"`
		Name string `json:"name"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in); err != nil {
		writeErr(w, 400, tr(language(r), "bad request"))
		return
	}
	if err := s.setLabel(strings.ToUpper(strings.ReplaceAll(in.IBAN, " ", "")), in.Name); err != nil {
		var pe *payError
		if errors.As(err, &pe) {
			writeErr(w, pe.code, tr(language(r), pe.msg, pe.args...))
			return
		}
		fmt.Fprintln(os.Stderr, "label:", err)
		writeErr(w, 500, tr(language(r), "could not save"))
		return
	}
	writeJSON(w, 200, map[string]any{"ok": true})
}
