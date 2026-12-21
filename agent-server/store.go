package main

// Conversations on disk, so a follow-up can come hours later: one JSON file per conversation in
// data/convs/, deleted after 30 days without a new question (or on request from the phone).
// Each turn keeps the question and answer as shown, and the API messages of that turn as sent and
// received, so the conversation can be continued exactly.

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"sync"
	"time"
)

const keepConvs = 30 * 24 * time.Hour
const maxTurns = 30

type turn struct {
	Q    string            `json:"q"`
	A    string            `json:"a"`
	At   time.Time         `json:"at"`
	Msgs []json.RawMessage `json:"msgs"` // the user message, then every assistant message of this turn
}

type storedConv struct {
	ID      string    `json:"id"`
	Created time.Time `json:"created"`
	Updated time.Time `json:"updated"`
	Turns   []turn    `json:"turns"`
}

type convSummary struct {
	ID      string    `json:"id"`
	Title   string    `json:"title"` // the first question
	Last    string    `json:"last"`  // the latest question
	Updated time.Time `json:"updated"`
	Turns   int       `json:"turns"`
}

type store struct {
	dir string
	mu  sync.Mutex
}

var validID = regexp.MustCompile(`^[0-9a-f]{24}$`)

func newStore(dataDir string) (*store, error) {
	s := &store{dir: filepath.Join(dataDir, "convs")}
	if err := os.MkdirAll(s.dir, 0o700); err != nil {
		return nil, err
	}
	s.purge()
	return s, nil
}

func (s *store) path(id string) string { return filepath.Join(s.dir, id+".json") }

// load returns the conversation, or nil when it does not exist (any more).
func (s *store) load(id string) *storedConv {
	if !validID.MatchString(id) {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	b, err := os.ReadFile(s.path(id))
	if err != nil {
		return nil
	}
	var c storedConv
	if json.Unmarshal(b, &c) != nil || time.Since(c.Updated) > keepConvs {
		return nil
	}
	return &c
}

func (s *store) save(c *storedConv) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	b, err := json.Marshal(c)
	if err != nil {
		return err
	}
	tmp := s.path(c.ID) + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, s.path(c.ID))
}

func (s *store) remove(id string) error {
	if !validID.MatchString(id) {
		return errors.New("bad id")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	err := os.Remove(s.path(id))
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	return err
}

// list: newest first, without the API messages.
func (s *store) list() []convSummary {
	s.purge()
	s.mu.Lock()
	defer s.mu.Unlock()
	files, _ := filepath.Glob(filepath.Join(s.dir, "*.json"))
	out := []convSummary{}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			continue
		}
		var c storedConv
		if json.Unmarshal(b, &c) != nil || len(c.Turns) == 0 {
			continue
		}
		out = append(out, convSummary{ID: c.ID, Title: c.Turns[0].Q, Last: c.Turns[len(c.Turns)-1].Q,
			Updated: c.Updated, Turns: len(c.Turns)})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Updated.After(out[j].Updated) })
	return out
}

// purge deletes conversations older than keepConvs.
func (s *store) purge() {
	s.mu.Lock()
	defer s.mu.Unlock()
	files, _ := filepath.Glob(filepath.Join(s.dir, "*.json"))
	for _, f := range files {
		if st, err := os.Stat(f); err == nil && time.Since(st.ModTime()) > keepConvs {
			_ = os.Remove(f)
		}
	}
}
