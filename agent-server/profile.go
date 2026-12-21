package main

// "About me" by voice: three fixed sentences edit data/profile.txt directly, without asking Claude,
// so nothing gets into the profile by accident. Each language has its own phrases, and the reply is
// in the language of the phrase:
//   "Remember (that) <sentence>"     adds a line         (nl: "Onthoud (voortaan) (dat) …")
//   "What do you know about me?"     reads it back       (nl: "Wat weet je over mij?")
//   "Forget the last one"            removes the last    (nl: "Vergeet het laatste")

import (
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"unicode"
	"unicode/utf8"
)

type profilePhrases struct {
	lang                        string
	remember, whatKnown, forget *regexp.Regexp
}

var (
	phrases = []profilePhrases{
		{
			lang:      "en",
			remember:  regexp.MustCompile(`(?i)^\s*(?:please\s+)?remember\b[\s,:;.]*(?:(?:from\s+now\s+on|always|please|that)\b[\s,:;.]*)*(.*)$`),
			whatKnown: regexp.MustCompile(`(?i)^\s*what\s+do\s+you\s+(?:know|remember)\s+about\s+me\b`),
			forget:    regexp.MustCompile(`(?i)^\s*forget\s+(?:the\s+)?last\s+(?:one|thing|line)\b`),
		},
		{
			lang:      "nl",
			remember:  regexp.MustCompile(`(?i)^\s*(?:onthoud|onthou|onthoudt|onthouden)\b[\s,:;.]*(?:(?:voortaan|alsjeblieft|even|graag|dat)\b[\s,:;.]*)*(.*)$`),
			whatKnown: regexp.MustCompile(`(?i)^\s*wat\s+(?:weet|onthoud)\s+(?:je|jij)\s+(?:allemaal\s+)?(?:over|van)\s+mij\b`),
			forget:    regexp.MustCompile(`(?i)^\s*vergeet\s+(?:het|dat|de)\s+laatste\b`),
		},
	}
	profileMu sync.Mutex
)

const maxProfileLines = 40

func profilePath(c config) string { return filepath.Join(c.DataDir, "profile.txt") }

func readProfileLines(c config) []string {
	b, _ := os.ReadFile(profilePath(c))
	var out []string
	for _, l := range strings.Split(string(b), "\n") {
		if l = strings.TrimSpace(l); l != "" {
			out = append(out, l)
		}
	}
	return out
}

func writeProfileLines(c config, lines []string) error {
	tmp := profilePath(c) + ".tmp"
	if err := os.WriteFile(tmp, []byte(strings.Join(lines, "\n")+"\n"), 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, profilePath(c))
}

// profileCommand handles the three sentences; ok=false means the question is a normal one.
// tidy (may be nil) rewrites a remembered sentence into a clean line.
func profileCommand(c config, q string, tidy func(string) string) (reply string, ok bool, err error) {
	q = strings.TrimSpace(q)
	for _, p := range phrases {
		if reply, ok, err = p.handle(c, q, tidy); ok {
			return
		}
	}
	return "", false, nil
}

func (p profilePhrases) handle(c config, q string, tidy func(string) string) (string, bool, error) {
	l := p.lang
	switch {
	case p.whatKnown.MatchString(q):
		lines := readProfileLines(c)
		if len(lines) == 0 {
			return tr(l, "I don't know anything about you yet. Say \"remember that\" and what I should know."), true, nil
		}
		return tr(l, "This is what I know about you:") + "\n- " + strings.Join(lines, "\n- "), true, nil

	case p.forget.MatchString(q):
		profileMu.Lock()
		defer profileMu.Unlock()
		lines := readProfileLines(c)
		if len(lines) == 0 {
			return tr(l, "There is nothing to forget."), true, nil
		}
		last := lines[len(lines)-1]
		if err := writeProfileLines(c, lines[:len(lines)-1]); err != nil {
			return "", true, err
		}
		return tr(l, "Forgotten: %s", last), true, nil

	case p.remember.MatchString(q):
		fact := cleanFact(p.remember.FindStringSubmatch(q)[1])
		if utf8.RuneCountInString(fact) >= 3 && tidy != nil {
			fact = cleanFact(tidy(fact))
		}
		if utf8.RuneCountInString(fact) < 3 {
			return tr(l, "What should I remember? Say for example: remember that I am vegetarian."), true, nil
		}
		profileMu.Lock()
		defer profileMu.Unlock()
		lines := readProfileLines(c)
		for _, x := range lines {
			if strings.EqualFold(x, fact) {
				return tr(l, "I knew that already: %s", fact), true, nil
			}
		}
		if len(lines) >= maxProfileLines {
			return tr(l, "The note about you is full. Say \"forget the last one\" or have it cleaned up."), true, nil
		}
		if err := writeProfileLines(c, append(lines, fact)); err != nil {
			return "", true, err
		}
		return tr(l, "Remembered: %s", fact), true, nil
	}
	return "", false, nil
}

// cleanFact: one tidy line, a capital first letter and a full stop.
func cleanFact(s string) string {
	s = strings.Join(strings.Fields(s), " ")
	s = strings.Trim(s, " ,;:")
	if r := []rune(s); len(r) > 200 {
		s = string(r[:200])
	}
	if s == "" {
		return s
	}
	r := []rune(s)
	r[0] = unicode.ToUpper(r[0])
	s = string(r)
	if !strings.HasSuffix(s, ".") && !strings.HasSuffix(s, "!") && !strings.HasSuffix(s, "?") {
		s += "."
	}
	return s
}
