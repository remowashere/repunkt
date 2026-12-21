package main

import (
	"os"
	"testing"
)

func TestCents(t *testing.T) {
	for in, want := range map[string]int64{"100.00": 10000, "12,5": 1250, "0.01": 1, "7": 700} {
		if got, err := cents(in); err != nil || got != want {
			t.Errorf("%s: %d %v", in, got, err)
		}
	}
	for _, bad := range []string{"", "1.234", "-5", "abc", "1,2,3", "99999999"} {
		if _, err := cents(bad); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
}

func TestMatchPayee(t *testing.T) {
	list := []payee{{Name: "Anouk de Vries", IBAN: "NL91ABNA0417164300"}, {Name: "Piet Jansen", IBAN: "NL20INGB0001234567"},
		{Name: "Pieter Bos", IBAN: "BE68539007547034"}, {Name: "Spaarrekening", IBAN: "NL02ABNA0123456789", Own: true}}

	p := transferProposal{Name: "anouk"}
	matchPayee(&p, list)
	if p.IBAN != "NL91ABNA0417164300" || !p.Known || p.Name != "Anouk de Vries" {
		t.Errorf("name: %+v", p)
	}
	p = transferProposal{Name: "Piet"}
	matchPayee(&p, list)
	if p.IBAN != "" || len(p.Candidates) != 2 {
		t.Errorf("two Piets: %+v", p)
	}
	p = transferProposal{IBAN: "NL20INGB0001234567"}
	matchPayee(&p, list)
	if p.Name != "Piet Jansen" || !p.Known {
		t.Errorf("iban: %+v", p)
	}
	p = transferProposal{Name: "Klaas"}
	matchPayee(&p, list)
	if p.IBAN != "" || len(p.Notes) != 1 {
		t.Errorf("unknown: %+v", p)
	}
}

func TestPIN(t *testing.T) {
	c := config{DataDir: t.TempDir()}
	if err := setPIN(c, "12a4"); err == nil {
		t.Error("letters accepted")
	}
	if err := setPIN(c, "4821"); err != nil {
		t.Fatal(err)
	}
	if !pinOK(c, "4821") || pinOK(c, "4822") || pinOK(c, "") {
		t.Error("pin check wrong")
	}
	st, _ := os.Stat(c.pinPath())
	if st.Mode().Perm() != 0o600 {
		t.Error("pin file mode", st.Mode())
	}
}

func TestNearIBAN(t *testing.T) {
	list := []payee{{Name: "Partner", IBAN: "NL91ABNA0417164300"}, {Name: "Other", IBAN: "NL20INGB0001234567"}}
	p := parseTransfer("1 Cent naar nl91ab na 041716430 met omschrijving test")
	matchPayee(&p, list)
	if len(p.Candidates) != 1 || p.Candidates[0].Name != "Partner" || p.IBAN != "" {
		t.Errorf("near: %+v", p)
	}
	p = parseTransfer("1 cent naar NL91, ABNA 0417164301 met omschrijving test") // one digit different
	matchPayee(&p, list)
	if len(p.Candidates) != 1 || p.Candidates[0].Name != "Partner" {
		t.Errorf("near (changed digit): %+v", p)
	}
	p = parseTransfer("1 cent naar NL91, ABNA 04171643 met omschrijving test") // two digits off, as heard
	matchPayee(&p, list)
	if len(p.Candidates) != 1 {
		t.Errorf("near (two off): %+v", p)
	}
	p = parseTransfer("1 cent naar NL93 ABNA 1234 5678 90")
	matchPayee(&p, list)
	if len(p.Candidates) != 0 {
		t.Errorf("far number matched: %+v", p)
	}
}

func TestForHolder(t *testing.T) {
	list := []payee{{Name: "Shop", IBAN: "A", holders: map[int64]bool{2: true}}, {Name: "Friend", IBAN: "B", holders: map[int64]bool{1: true}},
		{Name: "Savings", IBAN: "C", Own: true}}
	got := forHolder(list, 1)
	if len(got) != 2 || got[0].Name != "Friend" || got[1].Name != "Savings" {
		t.Errorf("%+v", got)
	}
	if len(forHolder(list, 0)) != 3 {
		t.Error("holder 0 should give all")
	}
}

func TestNameAndBank(t *testing.T) {
	list := []payee{{Name: "A DE VRIES", IBAN: "NL91ABNA0417164300", Last: "2024-09-22"},
		{Name: "A. de Vries", IBAN: "NL57BUNQ2060000001", Last: "2026-05-23"}, {Name: "Piet Jansen", IBAN: "NL20INGB0001234567"}}
	if nameMatch("Anouk de Vries", "A. de Vries") != 1 || nameMatch("Anouk de Vries", "A DE VRIES") != 1 ||
		nameMatch("Bert de Vries", "A. de Vries") != 0 || nameMatch("anouk", "Anouk de Vries") != 2 {
		t.Error("nameMatch")
	}
	p := transferProposal{Name: "Anouk de Vries"}
	matchPayee(&p, list)
	if len(p.Candidates) != 2 || p.Candidates[0].Last != "2026-05-23" || p.IBAN != "" {
		t.Errorf("two loose accounts, newest first, none filled in: %+v", p)
	}
	// even one loose match (could be a parent with the same initial) is only a choice
	p = parseTransfer("Maak 1 cent over naar Anouk de Vries op bunq")
	if p.Name != "Anouk de Vries" || p.Bank != "BUNQ" {
		t.Fatalf("bank word: %+v", p)
	}
	matchPayee(&p, list)
	if p.IBAN != "" || len(p.Candidates) != 1 {
		t.Errorf("loose + bank: choice, not filled in: %+v", p)
	}
	if n, b := cutBank("Anouk op haar ABN AMRO"); n != "Anouk" || b != "ABNA" {
		t.Errorf("cutBank: %q %q", n, b)
	}
}
