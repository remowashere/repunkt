package main

import "testing"

// NL91ABNA0417164300 and NL20INGB0001234567 are well-known example IBANs with valid check digits.
func TestParseTransfer(t *testing.T) {
	cases := []struct {
		in                       string
		amount, iban, name, desc string
		missing                  int
		notes                    int
	}{
		{`Zet een overboeking klaar van 100 euro naar rekeningnummer NL91 ABNA 0417 1643 00 met omschrijving "cadeau".`,
			"100.00", "NL91ABNA0417164300", "", "cadeau", 0, 0},
		{"Maak 12,50 euro over naar NL20INGB0001234567 omschrijving pizza", "12.50", "NL20INGB0001234567", "", "pizza", 0, 0},
		{"Maak €1.250 over naar NL 20 INGB 0001 2345 67", "1250.00", "NL20INGB0001234567", "", "", 0, 0},
		{"Stuur vijfentwintig euro naar Anouk voor de boodschappen", "25.00", "", "Anouk", "de boodschappen", 0, 0},
		{"Overboeking van honderdvijftig euro naar mama", "150.00", "", "mama", "", 0, 0},
		{"Maak 12 euro 50 over naar Piet", "12.50", "", "Piet", "", 0, 0},
		// one digit misheard: check digits fail
		{"Zet 100 euro klaar naar NL91 ABNA 0417 1643 01 met omschrijving cadeau", "100.00", "", "", "cadeau", 1, 1},
		// the example from the question: too short to be an IBAN
		{"Zet een overboeking klaar van 100 euro naar rekeningnummer NL123456 met omschrijving cadeau", "100.00", "", "", "cadeau", 1, 1},
		{"Maak geld over naar Piet", "", "", "Piet", "", 1, 0},
		// "cent" is cents, not euros
		{"1 cent naar NL91 ABNA 0417 1643 00 met omschrijving test", "0.01", "NL91ABNA0417164300", "", "test", 0, 0},
		{"Maak vijftig cent over naar Piet", "0.50", "", "Piet", "", 0, 0},
		// as faster-whisper wrote it (TTS test): bank code misheard, digits with dashes -> repaired, with a note
		{"1 cent naar nl91-apna 04-17-16-43-00 met omschrijvingtest", "0.01", "NL91ABNA0417164300", "", "test", 0, 1},
		// groups separated by commas, as faster-whisper writes them with hotwords
		{"1 cent naar NL 91 ABNA 04, 17, 16, 43, 00 met omschrijvingtest.", "0.01", "NL91ABNA0417164300", "", "test", 0, 0},
		{"1 cent naar NL91, ABNA 0417164301 met omschrijvingtest.", "0.01", "", "", "test", 1, 1},
		// a digit dropped: not accepted, kept as "heard" for near matches
		{"1 Cent naar nl91ab na 041716430 met omschrijvingtest.", "0.01", "", "", "test", 1, 1},
		// as faster-whisper wrote it: the spelled N heard as "en" -> "&"
		{"Zet een overboeking klaar van 100 euro na rekening nummer NL 91 AB&A 0417164300 met omschrijving cadeau.",
			"100.00", "NL91ABNA0417164300", "", "cadeau", 0, 0},
	}
	for _, c := range cases {
		p := parseTransfer(c.in)
		if p.Amount != c.amount || p.IBAN != c.iban || p.Name != c.name || p.Description != c.desc ||
			len(p.Missing) != c.missing || len(p.Notes) != c.notes {
			t.Errorf("%q\n got  %+v\n want amount=%s iban=%s name=%s desc=%s missing=%d notes=%d",
				c.in, p, c.amount, c.iban, c.name, c.desc, c.missing, c.notes)
		}
	}
}

func TestDutchNumber(t *testing.T) {
	for in, want := range map[string]int{"honderd": 100, "vijfentwintig": 25, "drieëntwintig": 23,
		"tweehonderdvijftig": 250, "duizend": 1000, "tweeduizendvijfhonderd": 2500, "twaalf": 12, "zeventien": 17} {
		if got, ok := dutchNumber(in); !ok || got != want {
			t.Errorf("%s: got %d,%v want %d", in, got, ok, want)
		}
	}
}
