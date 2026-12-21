package main

import (
	"os"
	"strings"
	"testing"
)

func TestProfileCommands(t *testing.T) {
	c := config{DataDir: t.TempDir()}
	os.WriteFile(profilePath(c), []byte("Woont in Utrecht.\n"), 0o600)
	cases := []struct{ q, want string }{
		{"Onthoud voortaan dat ik vegetariër ben.", "Onthouden: Ik vegetariër ben."},
		{"onthoud: mijn auto is een Volvo", "Onthouden: Mijn auto is een Volvo."},
		{"Onthoud voortaan dat ik vegetariër ben", "Wist ik al"},
		{"Wat weet je over mij?", "- Mijn auto is een Volvo."},
		{"Vergeet het laatste.", "Vergeten: Mijn auto is een Volvo."},
		{"Onthoud", "Wat moet ik onthouden?"},
		{"Remember that my car is a Saab", "Remembered: My car is a Saab."},
		{"What do you know about me?", "This is what I know about you:"},
		{"Forget the last one", "Forgotten: My car is a Saab."},
	}
	for _, k := range cases {
		got, ok, err := profileCommand(c, k.q, nil)
		if !ok || err != nil || !strings.Contains(got, k.want) {
			t.Errorf("%q -> %q (ok %v, err %v), want %q", k.q, got, ok, err, k.want)
		}
	}
	if _, ok, _ := profileCommand(c, "Hoe onthoud je de tafels van 7?", nil); ok {
		t.Error("a normal question was taken as a command")
	}
	if _, ok, _ := profileCommand(c, "How do I remember the times tables?", nil); ok {
		t.Error("a normal question was taken as a command")
	}
	if lines := readProfileLines(c); len(lines) != 2 {
		t.Errorf("profile: %q", lines)
	}
}
