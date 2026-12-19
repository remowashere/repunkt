// mp02-gateway: a small bridge between the Punkt MP02 app "Chat" and your own Matrix homeserver.
//
// The gateway is an ordinary (end-to-end encrypted) Matrix session of your own account. It decrypts messages in
// memory only and offers the phone a small JSON API, to be put behind HTTPS (reverse proxy).
// On disk: the session (access token + device id), the crypto store (keys, encrypted with the pickle key) and the
// hashes of the phone tokens. See README.md.
//
// Commands:
//
//	mp02-gateway login           once: asks for the password (or MP02GW_PASSWORD), creates the session "MP02-gateway"
//	mp02-gateway verify [wait]   once, while serve is NOT running: verify the session with another device (emoji)
//	mp02-gateway token [--url U] [label]
//	                             new phone token, shown once; with --url prints the complete mp02_chat.txt
//	mp02-gateway serve           run the API
package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/rs/zerolog"
	"golang.org/x/term"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/id"
)

type config struct {
	Homeserver string // e.g. http://synapse:8008
	DataDir    string // session, crypto store, phone tokens
	PickleKey  string // secret, encrypts the crypto store
	Listen     string // e.g. :8090
	IPHeader   string // header with the client IP set by your reverse proxy (e.g. CF-Connecting-IP, X-Real-IP); empty = connection address
	AllowAll   bool   // also show rooms without a bridge (DMs, groups)
	Debug      bool

	// Dictation (speech to text). The backend is any OpenAI-compatible
	// transcription server (…/v1/audio/transcriptions): locally a faster-whisper
	// container on the same network, or an online model. Switching between them is
	// just these three variables; the phone never changes. Empty URL = dictation off.
	STTURL      string // base URL, e.g. http://mp02-stt:8000 (local) or https://api.openai.com (online)
	STTKey      string // bearer token for the backend; empty for the local sidecar
	STTModel    string // model id, e.g. Systran/faster-whisper-base (local) or whisper-1 (OpenAI)
	STTLang     string // language hint, e.g. "nl"; empty = auto-detect
	STTHotwords string // bias words sent as the faster-whisper "hotwords" field (names/terms); empty = none
	STTVad      string // "true"/"1": send vad_filter=true (strips silence, fewer hallucinations); empty = not sent
}

func loadConfig() config {
	return config{
		Homeserver:  os.Getenv("MP02GW_HOMESERVER"),
		DataDir:     envOr("MP02GW_DATA", "./data"),
		PickleKey:   os.Getenv("MP02GW_PICKLE_KEY"),
		Listen:      envOr("MP02GW_LISTEN", "127.0.0.1:8090"),
		IPHeader:    os.Getenv("MP02GW_IP_HEADER"),
		AllowAll:    os.Getenv("MP02GW_ALLOW_ALL") == "1",
		Debug:       os.Getenv("MP02GW_DEBUG") == "1",
		STTURL:      os.Getenv("MP02GW_STT_URL"),
		STTKey:      os.Getenv("MP02GW_STT_KEY"),
		STTModel:    envOr("MP02GW_STT_MODEL", "Systran/faster-whisper-base"),
		STTLang:     os.Getenv("MP02GW_STT_LANG"),
		STTHotwords: os.Getenv("MP02GW_STT_HOTWORDS"),
		STTVad:      os.Getenv("MP02GW_STT_VAD"),
	}
}

func envOr(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

type session struct {
	Homeserver  string      `json:"homeserver"`
	UserID      id.UserID   `json:"user_id"`
	DeviceID    id.DeviceID `json:"device_id"`
	AccessToken string      `json:"access_token"`
}

func (c config) sessionPath() string { return filepath.Join(c.DataDir, "session.json") }
func (c config) tokensPath() string  { return filepath.Join(c.DataDir, "phone-tokens") }
func (c config) cryptoPath() string  { return filepath.Join(c.DataDir, "crypto.db") }

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: mp02-gateway login | verify [wait] | token [--url URL] [label] | serve")
		os.Exit(2)
	}
	c := loadConfig()
	if err := os.MkdirAll(c.DataDir, 0o700); err != nil {
		fatal(err)
	}
	var err error
	switch os.Args[1] {
	case "login":
		err = login(c)
	case "token":
		err = newToken(c, os.Args[2:])
	case "verify":
		err = verify(c)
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

// login creates a new session ("MP02-gateway") once. The password is not stored.
func login(c config) error {
	if _, err := os.Stat(c.sessionPath()); err == nil {
		return errors.New("a session already exists (" + c.sessionPath() + "); remove it first to log in again")
	}
	user := os.Getenv("MP02GW_USER")
	if c.Homeserver == "" || user == "" {
		return errors.New("MP02GW_HOMESERVER and MP02GW_USER are required")
	}
	pass := os.Getenv("MP02GW_PASSWORD")
	if pass == "" {
		var err error
		if pass, err = askPassword("Password for " + user + ": "); err != nil {
			return err
		}
	}
	if pass == "" {
		return errors.New("no password given")
	}
	cli, err := mautrix.NewClient(c.Homeserver, "", "")
	if err != nil {
		return err
	}
	resp, err := cli.Login(context.Background(), &mautrix.ReqLogin{
		Type:                     mautrix.AuthTypePassword,
		Identifier:               mautrix.UserIdentifier{Type: mautrix.IdentifierTypeUser, User: user},
		Password:                 pass,
		InitialDeviceDisplayName: "MP02-gateway",
	})
	if err != nil {
		return err
	}
	s := session{Homeserver: c.Homeserver, UserID: resp.UserID, DeviceID: resp.DeviceID, AccessToken: resp.AccessToken}
	b, _ := json.MarshalIndent(s, "", "  ")
	if err := os.WriteFile(c.sessionPath(), b, 0o600); err != nil {
		return err
	}
	fmt.Printf("logged in as %s, session %s\n", s.UserID, s.DeviceID)
	return nil
}

// askPassword reads without echo from the terminal (docker compose run -it), or one line from stdin otherwise.
func askPassword(prompt string) (string, error) {
	fmt.Fprint(os.Stderr, prompt)
	defer fmt.Fprintln(os.Stderr)
	if term.IsTerminal(int(os.Stdin.Fd())) {
		b, err := term.ReadPassword(int(os.Stdin.Fd()))
		return string(b), err
	}
	line, err := bufio.NewReader(os.Stdin).ReadString('\n')
	if err != nil && line == "" {
		return "", errors.New("no password given")
	}
	return strings.TrimRight(line, "\r\n"), nil
}

func readSession(c config) (session, error) {
	var s session
	b, err := os.ReadFile(c.sessionPath())
	if err != nil {
		return s, fmt.Errorf("no session, run 'login' first: %w", err)
	}
	return s, json.Unmarshal(b, &s)
}

// newToken creates a phone token. Only its SHA-256 is stored (one per line, with date and label).
// With --url the complete mp02_chat.txt for the phone is printed (add cf_id/cf_secret yourself if you use
// Cloudflare Access).
func newToken(c config, args []string) error {
	url, label := "", "mp02"
	var rest []string
	for i := 0; i < len(args); i++ {
		if args[i] == "--url" && i+1 < len(args) {
			url = strings.TrimRight(args[i+1], "/")
			i++
		} else {
			rest = append(rest, args[i])
		}
	}
	if len(rest) > 0 {
		label = strings.Join(rest, " ")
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
	if _, err := fmt.Fprintf(f, "%s %s %s\n", hex.EncodeToString(sum[:]), time.Now().Format("2006-01-02"), label); err != nil {
		return err
	}
	if url != "" {
		fmt.Printf("url=%s\ntoken=%s\n", url, tok)
	} else {
		fmt.Println(tok)
	}
	return nil
}

// tokenOK compares in constant time against the stored hashes. The file is read on every request,
// so revoking (deleting the line) takes effect immediately.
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
		if len(f) > 0 && subtle.ConstantTimeCompare([]byte(f[0]), want) == 1 {
			ok = true
		}
	}
	return ok
}

func logger(c config) zerolog.Logger {
	lvl := zerolog.InfoLevel
	if c.Debug {
		lvl = zerolog.DebugLevel
	}
	return zerolog.New(zerolog.ConsoleWriter{Out: os.Stderr, TimeFormat: time.RFC3339}).Level(lvl).With().Timestamp().Logger()
}
