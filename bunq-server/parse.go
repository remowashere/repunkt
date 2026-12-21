package main

// Turning a dictated sentence into a proposed transfer. The parser understands spoken Dutch (the
// language bunq's Dutch users speak; the word lists below are Dutch on purpose), e.g.
//   "Zet een overboeking klaar van 100 euro naar NL91 ABNA 0417 1643 00 met omschrijving cadeau"
//   ("Prepare a transfer of 100 euro to NL91 ABNA 0417 1643 00 with description gift")
// This is a plain parser, no AI model: it is predictable, runs offline and cannot be
// talked into anything. The result is always only a proposal that the user checks on the
// phone. An IBAN is only accepted if its check digits are right, which catches most
// mishearings by the speech recognition.

import (
	"fmt"
	"math/big"
	"regexp"
	"strconv"
	"strings"
	"unicode"
)

type transferProposal struct {
	Amount      string   `json:"amount,omitempty"` // "100.00", in euro
	IBAN        string   `json:"iban,omitempty"`   // without spaces, check digits verified
	Name        string   `json:"name,omitempty"`   // "naar <name>", for matching a known payee
	Description string   `json:"description,omitempty"`
	Missing     []string `json:"missing,omitempty"` // amount, to
	Notes       []string `json:"notes,omitempty"`   // shown on the phone, in its language (filled from notes)
	Known       bool     `json:"known,omitempty"`   // the IBAN belongs to a known payee (filled in by the server)
	Candidates  []payee  `json:"candidates,omitempty"`
	Text        string   `json:"text,omitempty"`  // what was understood, when dictated
	Heard       string   `json:"heard,omitempty"` // an account number that did not check out, for near matches
	Bank        string   `json:"bank,omitempty"`  // bank code named in the sentence ("naar Anouk op bunq"), to pick among several accounts
	notes       []note   // English, see localize
}

// note: a message for the phone in English (a fmt format), translated when the response is written.
type note struct {
	msg  string
	args []any
}

func (p *transferProposal) note(msg string, args ...any) { p.notes = append(p.notes, note{msg, args}) }

// localize fills Notes in the phone's language.
func (p *transferProposal) localize(lang string) {
	p.Notes = nil
	for _, n := range p.notes {
		p.Notes = append(p.Notes, tr(lang, n.msg, n.args...))
	}
}

// Spoken bank names -> IBAN bank code.
var bankWords = map[string]string{"abn": "ABNA", "abnamro": "ABNA", "amro": "ABNA", "ing": "INGB", "rabo": "RABO", "rabobank": "RABO",
	"bunq": "BUNQ", "bunk": "BUNQ", "asn": "ASNB", "sns": "SNSB", "knab": "KNAB", "regiobank": "RBRB", "triodos": "TRIO", "revolut": "REVO"}

// cutBank takes a bank name (and "op haar", "bij", …) off the end of a spoken name.
func cutBank(name string) (string, string) {
	w := strings.Fields(name)
	code := ""
	for len(w) > 0 {
		last := strings.ToLower(strings.Trim(w[len(w)-1], ".,!?"))
		if c, ok := bankWords[strings.ReplaceAll(last, "-", "")]; ok && (code == "" || code == c) {
			code = c // "ABN AMRO": both words name the same bank
		} else if code == "" || !(last == "op" || last == "haar" || last == "zijn" || last == "bij" || last == "de" || last == "rekening" || last == "amro") {
			break
		}
		w = w[:len(w)-1]
	}
	return strings.Join(w, " "), code
}

// Bank codes of Dutch IBANs (positions 5-8), to repair a misheard letter ("APNA" -> "ABNA").
var nlBanks = []string{"ABNA", "ASNB", "BUNQ", "INGB", "KNAB", "RABO", "RBRB", "SNSB", "TRIO", "FVLB", "REVO", "NTSB",
	"BITS", "ADYB", "HAND", "NWAB", "DEUT", "LPLN", "FTSB", "ARSN", "ISBK", "ZWLB", "BOFA", "CITI", "SOGE", "COBA"}

// IBAN lengths per country (the ones likely to be dictated; others are not recognised).
var ibanLen = map[string]int{"NL": 18, "BE": 16, "DE": 22, "FR": 27, "GB": 22, "ES": 24, "IT": 27,
	"LU": 20, "AT": 20, "IE": 22, "PT": 25, "DK": 18, "SE": 24, "CH": 21, "PL": 28, "FI": 18}

func ibanValid(s string) bool {
	n, ok := ibanLen[s[:2]]
	if !ok || len(s) != n {
		return false
	}
	var digits strings.Builder
	for _, r := range s[4:] + s[:4] {
		switch {
		case r >= '0' && r <= '9':
			digits.WriteRune(r)
		case r >= 'A' && r <= 'Z':
			digits.WriteString(strconv.Itoa(int(r-'A') + 10))
		default:
			return false
		}
	}
	v, ok := new(big.Int).SetString(digits.String(), 10)
	return ok && new(big.Int).Mod(v, big.NewInt(97)).Int64() == 1
}

var (
	reDesc = regexp.MustCompile(`(?i)\b(?:met\s+(?:de\s+)?omschrijving|omschrijving|onder\s+vermelding\s+van|voor)\s*:?\s*(.+)$`)
	// amount in digits: "100", "100,50", "1.250,00", "€ 12,5", "12 euro 50"
	reAmount = regexp.MustCompile(`(?i)(?:€\s*)?(\d{1,3}(?:\.\d{3})+|\d+)(?:[,.](\d{1,2}))?\s*(?:euro|eur|€)?(?:\s+(?:en\s+)?(\d{1,2})\s*(?:cent)?)?`)
	reTo     = regexp.MustCompile(`(?i)\bnaar\s+(.+)$`)
)

func parseTransfer(text string) transferProposal {
	var p transferProposal
	t := strings.TrimSpace(text)

	// description first, so its words are not taken for an amount or a name
	if m := reDesc.FindStringSubmatchIndex(t); m != nil {
		d := strings.TrimSpace(t[m[2]:m[3]])
		d = strings.Trim(d, " .!?\"'“”‘’„")
		if d != "" {
			p.Description = d
			t = strings.TrimSpace(t[:m[0]])
		}
	}

	// IBAN: look for country code + check digits and read on, ignoring spaces, until the length fits
	p.IBAN, t = findIBAN(t, &p)

	// amount: in digits first, otherwise in words ("honderd euro", "vijfentwintig euro")
	if amt, ok := findAmount(t); ok {
		p.Amount = amt
	} else {
		p.Missing = append(p.Missing, "amount")
	}

	// a name: "naar <words>" when there is no IBAN
	if p.IBAN == "" && len(p.notes) == 0 { // a misheard IBAN is not a name
		if m := reTo.FindStringSubmatch(t); m != nil {
			name := strings.TrimSpace(strings.Trim(m[1], " .!?"))
			name = strings.TrimPrefix(strings.TrimPrefix(name, "rekeningnummer "), "rekening ")
			name, p.Bank = cutBank(name)
			if name != "" && !strings.ContainsAny(name, "0123456789") {
				p.Name = name
			}
		}
	}
	if p.IBAN == "" && p.Name == "" {
		p.Missing = append(p.Missing, "to")
	}
	return p
}

func findIBAN(t string, p *transferProposal) (string, string) {
	// Speech recognition writes a spelled-out "N" ("en") as "&": "A B N A" becomes "AB&A". Same
	// length, so positions stay put; the check digits still decide whether the result is accepted.
	t = strings.ReplaceAll(t, "&", "N")
	up := strings.ToUpper(t)
	for i := 0; i+4 <= len(up); i++ {
		cc := up[i : i+2]
		n, ok := ibanLen[cc]
		if !ok || (i > 0 && unicode.IsLetter(rune(up[i-1]))) {
			continue
		}
		// read alphanumerics, skipping spaces, until n characters
		var b strings.Builder
		j := i
		for ; j < len(up) && b.Len() < n; j++ {
			c := up[j]
			switch {
			case c == ' ' || c == '-' || c == '.' || c == ',':
			case (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'):
				b.WriteByte(c)
			default:
				j = len(up) // stop
			}
		}
		cand := b.String()
		if len(cand) < 4 || cand[2] < '0' || cand[2] > '9' || cand[3] < '0' || cand[3] > '9' {
			continue
		}
		if cc == "NL" {
			return nlIBAN(t, up, i, p)
		}
		if len(cand) == n && ibanValid(cand) {
			return cand, strings.TrimSpace(t[:i]) + " " + strings.TrimSpace(t[min(j, len(t)):])
		}
		p.note("Account number not valid (check digits wrong or too short). Choose a payee or say it again.")
		return "", strings.TrimSpace(t[:i])
	}
	return "", t
}

// nlIBAN reads a Dutch IBAN by its fixed shape: NL, 2 check digits, 4 letters, 10 digits, with any
// spaces, dashes or dots in between. Speech recognition gets the shape right more often than the
// exact characters, so the shape tells where the number ends even when a digit went missing.
func nlIBAN(t, up string, i int, p *transferProposal) (string, string) {
	j := i + 2
	read := func(want int, ok func(byte) bool) string {
		var b strings.Builder
		for j < len(up) && (want == 0 || b.Len() < want) {
			c := up[j]
			if c == ' ' || c == '-' || c == '.' || c == ',' { // "04, 17, 16" as the recogniser writes groups
				j++
				continue
			}
			if !ok(c) {
				break
			}
			b.WriteByte(c)
			j++
		}
		return b.String()
	}
	digit := func(c byte) bool { return c >= '0' && c <= '9' }
	letter := func(c byte) bool { return c >= 'A' && c <= 'Z' }
	check := read(2, digit)
	bank := read(4, letter)
	acct := read(0, digit)
	if len(acct) > 12 {
		acct = acct[:12]
	}
	heard := "NL" + check + bank + acct
	rest := strings.TrimSpace(strings.TrimSpace(t[:i]) + " " + strings.TrimSpace(t[min(j, len(t)):]))
	if len(check) == 2 && len(bank) == 4 && len(acct) == 10 {
		if ibanValid(heard) {
			return heard, rest
		}
		// one misheard letter in the bank code: accept only if exactly one known code makes it valid
		var fixed []string
		for _, code := range nlBanks {
			if code != bank && hamming(code, bank) == 1 && ibanValid("NL"+check+code+acct) {
				fixed = append(fixed, code)
			}
		}
		if len(fixed) == 1 {
			p.note("Bank code heard as %s, corrected to %s. Check the account number.", bank, fixed[0])
			return "NL" + check + fixed[0] + acct, rest
		}
	}
	p.Heard = heard
	p.note("Account number not understood (%s). Choose the payee or say it again.", heard)
	return "", rest
}

func hamming(a, b string) int {
	if len(a) != len(b) {
		return 99
	}
	d := 0
	for i := range a {
		if a[i] != b[i] {
			d++
		}
	}
	return d
}

// levenshtein for short strings (account numbers).
func levenshtein(a, b string) int {
	prev := make([]int, len(b)+1)
	for j := range prev {
		prev[j] = j
	}
	for i := 1; i <= len(a); i++ {
		cur := make([]int, len(b)+1)
		cur[0] = i
		for j := 1; j <= len(b); j++ {
			cost := 1
			if a[i-1] == b[j-1] {
				cost = 0
			}
			cur[j] = min(prev[j]+1, cur[j-1]+1, prev[j-1]+cost)
		}
		prev = cur
	}
	return prev[len(b)]
}

var reCents = regexp.MustCompile(`(?i)(?:^|\s)(\d{1,2}|[a-zëé]+)\s*cent\b`)

func findAmount(t string) (string, bool) {
	// "1 cent", "één cent", "vijftig cent": only when no euro is mentioned ("12 euro 50 cent" is below)
	low := strings.ToLower(t)
	if !strings.Contains(low, "euro") && !strings.Contains(low, "€") {
		if m := reCents.FindStringSubmatch(t); m != nil {
			n, err := strconv.Atoi(m[1])
			if err != nil {
				w := strings.ToLower(m[1])
				if w == "een" || w == "één" {
					n, err = 1, nil
				} else if v, ok := dutchNumber(w); ok {
					n, err = v, nil
				}
			}
			if err == nil && n > 0 && n < 100 {
				return fmt.Sprintf("0.%02d", n), true
			}
		}
	}
	for _, m := range reAmount.FindAllStringSubmatch(t, -1) {
		whole := strings.ReplaceAll(m[1], ".", "")
		frac := m[2]
		if frac == "" {
			frac = m[3]
		}
		// a bare number without "euro" or "€" only counts if it is the only number
		if !strings.ContainsAny(strings.ToLower(m[0]), "€e") && len(reAmount.FindAllString(t, -1)) > 1 {
			continue
		}
		return money2(whole, frac)
	}
	// words
	if i := strings.Index(low, " euro"); i > 0 {
		words := strings.Fields(low[:i])
		if len(words) > 0 {
			if v, ok := dutchNumber(words[len(words)-1]); ok && v > 0 {
				return strconv.Itoa(v) + ".00", true
			}
		}
	}
	return "", false
}

func money2(whole, frac string) (string, bool) {
	w, err := strconv.Atoi(whole)
	if err != nil || w < 0 {
		return "", false
	}
	switch len(frac) {
	case 0:
		frac = "00"
	case 1:
		frac += "0"
	}
	if w == 0 && frac == "00" {
		return "", false
	}
	return strconv.Itoa(w) + "." + frac, true
}

// dutchNumber reads one written-out Dutch number up to 9999, e.g. "vijfentwintig",
// "honderdvijftig", "tweeduizend".
func dutchNumber(s string) (int, bool) {
	s = strings.ReplaceAll(strings.ReplaceAll(s, "ë", "e"), "-", "")
	if s == "" {
		return 0, false
	}
	units := []struct {
		w string
		v int
	}{{"twaalf", 12}, {"elf", 11}, {"tien", 10}, {"negen", 9}, {"acht", 8}, {"zeven", 7}, {"zes", 6},
		{"vijf", 5}, {"vier", 4}, {"drie", 3}, {"twee", 2}, {"een", 1}, {"één", 1}}
	teens := map[string]int{"dertien": 13, "veertien": 14, "vijftien": 15, "zestien": 16, "zeventien": 17,
		"achttien": 18, "negentien": 19}
	tens := []struct {
		w string
		v int
	}{{"twintig", 20}, {"dertig", 30}, {"veertig", 40}, {"vijftig", 50}, {"zestig", 60}, {"zeventig", 70},
		{"tachtig", 80}, {"negentig", 90}}

	var below100 func(string) (int, bool)
	below100 = func(x string) (int, bool) {
		if x == "" {
			return 0, true
		}
		if v, ok := teens[x]; ok {
			return v, true
		}
		for _, t := range tens {
			if x == t.w {
				return t.v, true
			}
			if strings.HasSuffix(x, "en"+t.w) { // "vijfentwintig"; "drieëntwintig" had its ë replaced above
				u := x[:len(x)-len("en"+t.w)]
				for _, un := range units {
					if u == un.w && un.v < 10 {
						return t.v + un.v, true
					}
				}
			}
		}
		for _, un := range units {
			if x == un.w {
				return un.v, true
			}
		}
		return 0, false
	}
	total := 0
	if i := strings.Index(s, "duizend"); i >= 0 {
		m := 1
		if i > 0 {
			v, ok := below100(s[:i])
			if !ok {
				return 0, false
			}
			m = v
		}
		total += m * 1000
		s = s[i+len("duizend"):]
	}
	if i := strings.Index(s, "honderd"); i >= 0 {
		m := 1
		if i > 0 {
			v, ok := below100(s[:i])
			if !ok {
				return 0, false
			}
			m = v
		}
		total += m * 100
		s = s[i+len("honderd"):]
	}
	v, ok := below100(s)
	if !ok {
		return 0, false
	}
	return total + v, total+v > 0
}
