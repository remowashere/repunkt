package main

// Paying from the phone.
//
// Rules (all enforced here, never on the phone):
//   - Payments are off unless BANK_PAYMENTS=1 (the emergency switch).
//   - Every transfer needs the PIN (a wrong one answers 422). Three wrong PINs block transfers for an hour (423).
//   - Between your own accounts: paid directly, not counted against the daily limit.
//   - To a known payee (someone you exchanged money with through bunq, or a contact on the phone
//     with this IBAN in it) and within the daily limit
//     (BANK_DAILY_LIMIT, euro): paid directly.
//   - Anything else (a new IBAN, or over the limit): created as a draft payment, which you approve
//     yourself in the bunq app. A misheard or unknown account number can never cost money unseen.
//   - Each transfer carries an idempotency key from the phone; the same key never pays twice.

import (
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	_ "time/tzdata" // the runtime image has no zone files
)

var amsterdam, _ = time.LoadLocation("Europe/Amsterdam")

// --- payees: everyone you exchanged money with through bunq, plus your own accounts

type payee struct {
	Name   string `json:"name"`
	IBAN   string `json:"iban"`
	Last   string `json:"last,omitempty"` // date of the most recent payment with them
	Own    bool   `json:"own,omitempty"`
	Holder string `json:"holder,omitempty"`  // for own accounts
	BankAs string `json:"bank_as,omitempty"` // the name bunq has, when you gave the payee your own name
	// the account holders (bunq users) whose accounts paid or were paid by this payee
	holders map[int64]bool
}

// usedBy: a payee of this holder (or, for own accounts, any holder: moving money between them is common).
func (p payee) usedBy(holder int64) bool { return p.Own || p.holders[holder] }

// forHolder: the payees of one holder; holder 0 = everyone.
func forHolder(list []payee, holder int64) []payee {
	if holder == 0 {
		return list
	}
	var out []payee
	for _, p := range list {
		if p.usedBy(holder) {
			out = append(out, p)
		}
	}
	return out
}

// holderOf: the holder of one of the accounts, 0 if unknown.
func (s *server) holderOf(accountID int64) int64 {
	if accountID == 0 {
		return 0
	}
	accs, err := s.bunq.accounts()
	if err != nil {
		return 0
	}
	for _, a := range accs {
		if a.ID == accountID {
			return a.HolderID
		}
	}
	return 0
}

type payeeCache struct {
	mu   sync.Mutex
	list []payee
	at   time.Time
}

// payees builds the list from the last 200 payments of every current and joint account. It is
// cached for 30 minutes; bunq allows only a few GETs per second, so the first build takes a while.
// payees: everyone from rawPayees, with the names you gave them (labels.json) instead of the bank's,
// so "A. de Vries" on two accounts and a parent with the same initial can become "Anouk (bunq)", "Anouk (ABN)" and "Mum".
func (s *server) payees() ([]payee, error) {
	raw, err := s.rawPayees()
	if err != nil {
		return nil, err
	}
	labels := s.labels()
	list := make([]payee, len(raw))
	for i, p := range raw {
		if l := labels[p.IBAN]; l != "" && !p.Own {
			p.BankAs, p.Name = p.Name, l
		}
		list[i] = p
	}
	sort.SliceStable(list, func(i, j int) bool {
		if list[i].Own != list[j].Own {
			return !list[i].Own
		}
		if list[i].Own {
			return false // keep the holder order
		}
		return fold(list[i].Name) < fold(list[j].Name)
	})
	return list, nil
}

func (c config) labelsPath() string { return filepath.Join(c.DataDir, "labels.json") }

// labels: IBAN -> the name you gave that payee.
func (s *server) labels() map[string]string {
	m := map[string]string{}
	if raw, err := os.ReadFile(s.cfg.labelsPath()); err == nil {
		_ = json.Unmarshal(raw, &m)
	}
	return m
}

// setLabel names a payee (empty name: back to the bank's name). Only known payees can be named:
// naming is not a way to make an unknown account look trusted.
func (s *server) setLabel(iban, name string) error {
	s.payMu.Lock()
	defer s.payMu.Unlock()
	raw, err := s.rawPayees()
	if err != nil {
		return err
	}
	found := false
	for _, p := range raw {
		if p.IBAN == iban && !p.Own {
			found = true
		}
	}
	if !found {
		return &payError{404, "Unknown payee", nil}
	}
	m := s.labels()
	name = strings.TrimSpace(name)
	if len([]rune(name)) > 40 {
		name = string([]rune(name)[:40])
	}
	if name == "" {
		delete(m, iban)
	} else {
		m[iban] = name
	}
	out, _ := json.MarshalIndent(m, "", "  ")
	tmp := s.cfg.labelsPath() + ".tmp"
	if err := os.WriteFile(tmp, out, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, s.cfg.labelsPath())
}

func (s *server) rawPayees() ([]payee, error) {
	s.pc.mu.Lock()
	defer s.pc.mu.Unlock()
	if s.pc.list != nil && time.Since(s.pc.at) < 30*time.Minute {
		return s.pc.list, nil
	}
	accs, err := s.bunq.accounts()
	if err != nil {
		return nil, err
	}
	byIBAN := map[string]payee{}
	for _, a := range accs {
		if a.IBAN != "" {
			holder := a.Holder
			if a.Own {
				holder = "Privé"
			}
			byIBAN[a.IBAN] = payee{Name: a.Name, IBAN: a.IBAN, Own: true, Holder: holder}
		}
	}
	for _, a := range accs {
		if a.Kind != "bank" && a.Kind != "joint" {
			continue
		}
		time.Sleep(1100 * time.Millisecond) // stay well under bunq's GET rate limit
		txs, err := s.bunq.paymentsN(a.ID, 0, 200)
		if err != nil {
			return nil, err
		}
		for _, t := range txs {
			iban := strings.ToUpper(strings.ReplaceAll(t.IBAN, " ", ""))
			if iban == "" || t.Counterpart == "" {
				continue
			}
			p, ok := byIBAN[iban]
			if ok && p.Own {
				continue
			}
			if !ok {
				p = payee{IBAN: iban, holders: map[int64]bool{}}
			}
			p.holders[a.HolderID] = true
			if t.Date > p.Last { // the most recent name they used
				p.Name, p.Last = t.Counterpart, t.Date
			}
			byIBAN[iban] = p
		}
	}
	list := make([]payee, 0, len(byIBAN))
	for _, p := range byIBAN {
		list = append(list, p)
	}
	// alphabetical (easy to find on a keypad); own accounts last, by holder
	sort.Slice(list, func(i, j int) bool {
		if list[i].Own != list[j].Own {
			return !list[i].Own
		}
		if list[i].Own && list[i].Holder != list[j].Holder {
			return list[i].Holder < list[j].Holder
		}
		return fold(list[i].Name) < fold(list[j].Name)
	})
	s.pc.list, s.pc.at = list, time.Now()
	return list, nil
}

// fold: lower case without accents, so "anouk" finds "Anouk" and "zoe" finds "Zoë".
var accents = strings.NewReplacer("á", "a", "à", "a", "â", "a", "ä", "a", "ã", "a", "å", "a", "é", "e", "è", "e", "ê", "e", "ë", "e",
	"í", "i", "ì", "i", "î", "i", "ï", "i", "ó", "o", "ò", "o", "ô", "o", "ö", "o", "õ", "o", "ø", "o", "ú", "u", "ù", "u",
	"û", "u", "ü", "u", "ç", "c", "ñ", "n", "ý", "y", "ÿ", "y")

func fold(s string) string { return accents.Replace(strings.ToLower(strings.TrimSpace(s))) }

// matchPayee fills in the IBAN for a spoken name, or the name for a known IBAN. With several
// matching names it returns them as candidates for the phone to choose from.
func matchPayee(p *transferProposal, list []payee) {
	if p.IBAN != "" {
		for _, x := range list {
			if x.IBAN == p.IBAN {
				p.Name, p.Known = x.Name, true
			}
		}
		return
	}
	if p.Heard != "" && p.Name == "" {
		// a misheard account number: offer known payees whose number is almost the same (up to two
		// digits more, less or different with the right bank code; one with a different bank code).
		// Only offered as a choice, never picked by itself.
		var near []payee
		for _, x := range list {
			if len(x.IBAN) < 8 || len(p.Heard) < 8 || x.IBAN[:2] != p.Heard[:2] {
				continue
			}
			bank := hamming(x.IBAN[4:8], p.Heard[4:8])
			d := levenshtein(x.IBAN[8:], p.Heard[8:])
			if (bank == 0 && d <= 2) || (bank == 1 && d == 0) {
				near = append(near, x)
			}
		}
		if len(near) > 0 {
			p.Candidates = near
			p.notes = []note{{"Account number not fully understood. Did you mean one of these?", nil}}
		}
		return
	}
	if p.Name == "" {
		return
	}
	// Two kinds of hits: the spoken name itself ("anouk" in "Anouk de Vries"), and the looser
	// initial + surname ("Anouk de Vries" ~ "A. de Vries"). The loose kind can be someone else with
	// the same initial (a parent, say), so it is only ever offered as a choice, never filled in.
	var hits, loose []payee
	for _, x := range list {
		if p.Bank != "" && (len(x.IBAN) < 8 || x.IBAN[4:8] != p.Bank) {
			continue
		}
		switch nameMatch(p.Name, x.Name) {
		case 2:
			hits = append(hits, x)
		case 1:
			loose = append(loose, x)
		}
	}
	newest := func(h []payee) { sort.SliceStable(h, func(i, j int) bool { return h[i].Last > h[j].Last }) }
	newest(hits)
	newest(loose)
	if len(hits) == 0 && len(loose) > 0 {
		p.Candidates = loose
		p.notes = []note{{"Not sure who \"%s\" is. Choose, or put the IBAN in the contact on your phone.", []any{p.Name}}}
		return
	}
	if len(hits) == 1 {
		p.Name, p.IBAN, p.Known = hits[0].Name, hits[0].IBAN, true
		p.Missing = remove(p.Missing, "to")
		return
	}
	if len(hits) > 1 {
		if len(hits) > 8 {
			hits = hits[:8]
		}
		p.Candidates = hits
		return
	}
	p.note("Nobody found named \"%s\". Choose a payee or say the account number.", p.Name)
}

func remove(list []string, v string) []string {
	out := list[:0]
	for _, x := range list {
		if x != v {
			out = append(out, x)
		}
	}
	return out
}

// --- PIN: PBKDF2-SHA256 with salt in data/pin; three failures block transfers for an hour

func (c config) pinPath() string    { return filepath.Join(c.DataDir, "pin") }
func (c config) ledgerPath() string { return filepath.Join(c.DataDir, "ledger.json") }

func pinHash(pin string, salt []byte) []byte {
	k, _ := pbkdf2.Key(sha256.New, pin, salt, 200000, 32)
	return k
}

func setPIN(c config, pin string) error {
	if len(pin) < 4 || len(pin) > 8 || strings.Trim(pin, "0123456789") != "" {
		return errors.New("PIN: 4 to 8 digits")
	}
	salt := make([]byte, 16)
	_, _ = rand.Read(salt)
	line := hex.EncodeToString(salt) + ":" + hex.EncodeToString(pinHash(pin, salt)) + "\n"
	return os.WriteFile(c.pinPath(), []byte(line), 0o600)
}

func pinOK(c config, pin string) bool {
	raw, err := os.ReadFile(c.pinPath())
	if err != nil {
		return false
	}
	parts := strings.Split(strings.TrimSpace(string(raw)), ":")
	if len(parts) != 2 {
		return false
	}
	salt, err1 := hex.DecodeString(parts[0])
	want, err2 := hex.DecodeString(parts[1])
	if err1 != nil || err2 != nil {
		return false
	}
	return subtle.ConstantTimeCompare(pinHash(pin, salt), want) == 1
}

// --- the transfer itself

type transferRequest struct {
	From        int64  `json:"from"`
	IBAN        string `json:"iban"`
	Name        string `json:"name"`
	Amount      string `json:"amount"` // "100.00"
	Description string `json:"description"`
	PIN         string `json:"pin"`
	Idem        string `json:"idem"`    // random per transfer, made by the phone
	Contact     bool   `json:"contact"` // the IBAN comes from a contact in the phone's address book
}

type transferResult struct {
	Mode    string `json:"mode"` // "paid" or "draft"
	ID      int64  `json:"id"`
	Message string `json:"message"`
}

type ledgerEntry struct {
	Day    string `json:"day"`
	Cents  int64  `json:"cents"`
	IBAN   string `json:"iban"`
	ID     int64  `json:"id"`
	Idem   string `json:"idem"`
	Mode   string `json:"mode"`
	Time   string `json:"time"`
	Result string `json:"result"`
}

type payState struct {
	mu       sync.Mutex
	fails    []time.Time
	blockTil time.Time
}

func cents(amount string) (int64, error) {
	a := strings.TrimSpace(strings.ReplaceAll(amount, ",", "."))
	whole, frac, _ := strings.Cut(a, ".")
	if whole == "" || len(frac) > 2 || strings.Trim(whole, "0123456789") != "" || strings.Trim(frac, "0123456789") != "" {
		return 0, errors.New("bad amount")
	}
	for len(frac) < 2 {
		frac += "0"
	}
	w, err := strconv.ParseInt(whole, 10, 64)
	if err != nil || w > 1_000_000 {
		return 0, errors.New("bad amount")
	}
	f, _ := strconv.ParseInt(frac, 10, 64)
	return w*100 + f, nil
}

func euro(c int64) string { return fmt.Sprintf("%d.%02d", c/100, c%100) }

func (s *server) readLedger() []ledgerEntry {
	var l []ledgerEntry
	raw, err := os.ReadFile(s.cfg.ledgerPath())
	if err == nil {
		_ = json.Unmarshal(raw, &l)
	}
	return l
}

func (s *server) writeLedger(l []ledgerEntry) error {
	// keep 60 days
	cut := time.Now().In(amsterdam).AddDate(0, 0, -60).Format("2006-01-02")
	out := l[:0]
	for _, e := range l {
		if e.Day >= cut {
			out = append(out, e)
		}
	}
	raw, _ := json.MarshalIndent(out, "", " ")
	tmp := s.cfg.ledgerPath() + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, s.cfg.ledgerPath())
}

// payError: an HTTP status and an English message (a fmt format with args), translated per request.
type payError struct {
	code int
	msg  string
	args []any
}

func (e *payError) Error() string { return tr("en", e.msg, e.args...) }

func (s *server) transfer(r transferRequest, lang string) (transferResult, error) {
	if !s.cfg.Payments {
		return transferResult{}, &payError{403, "Payments are switched off on the server", nil}
	}
	// PIN first, with the block
	s.ps.mu.Lock()
	if time.Now().Before(s.ps.blockTil) {
		s.ps.mu.Unlock()
		return transferResult{}, &payError{423, "Too many wrong PINs. Try again in an hour.", nil}
	}
	if !pinOK(s.cfg, r.PIN) {
		recent := s.ps.fails[:0]
		for _, t := range s.ps.fails {
			if time.Since(t) < time.Hour {
				recent = append(recent, t)
			}
		}
		s.ps.fails = append(recent, time.Now())
		left := 3 - len(s.ps.fails)
		if left <= 0 {
			s.ps.blockTil, s.ps.fails = time.Now().Add(time.Hour), nil
			s.ps.mu.Unlock()
			fmt.Fprintln(os.Stderr, "PIN blocked for an hour after 3 failures")
			return transferResult{}, &payError{423, "Three wrong PINs: payments are blocked for an hour.", nil}
		}
		s.ps.mu.Unlock()
		return transferResult{}, &payError{422, map[bool]string{true: "Wrong PIN (%d attempt left)", false: "Wrong PIN (%d attempts left)"}[left == 1], []any{left}}
	}
	s.ps.fails = nil
	s.ps.mu.Unlock()

	// one transfer at a time, so the daily limit cannot be raced
	s.payMu.Lock()
	defer s.payMu.Unlock()

	if len(r.Idem) < 16 || len(r.Idem) > 64 {
		return transferResult{}, &payError{400, "bad request", nil}
	}
	ledger := s.readLedger()
	for _, e := range ledger {
		if e.Idem == r.Idem { // the same transfer again (e.g. a retry after a dropped connection)
			return transferResult{Mode: e.Mode, ID: e.ID, Message: e.Result}, nil
		}
	}

	iban := strings.ToUpper(strings.ReplaceAll(r.IBAN, " ", ""))
	if len(iban) < 4 || !ibanValid(iban) {
		return transferResult{}, &payError{400, "Account number is not valid", nil}
	}
	c, err := cents(r.Amount)
	if err != nil || c <= 0 {
		return transferResult{}, &payError{400, "Amount is not valid", nil}
	}
	desc := strings.TrimSpace(r.Description)
	if len([]rune(desc)) > 140 {
		return transferResult{}, &payError{400, "Description too long (max. 140 characters)", nil}
	}
	accs, err := s.bunq.accounts()
	if err != nil {
		return transferResult{}, &payError{502, "Bank not reachable", nil}
	}
	var from *account
	for i := range accs {
		if accs[i].ID == r.From {
			from = &accs[i]
		}
	}
	if from == nil || !s.canPay(*from) {
		return transferResult{}, &payError{400, "Payments are not possible from this account", nil}
	}
	if from.IBAN == iban {
		return transferResult{}, &payError{400, "From and to are the same account", nil}
	}
	list, err := s.payees()
	if err != nil {
		return transferResult{}, &payError{502, "Bank not reachable", nil}
	}
	own, known, name := false, false, strings.TrimSpace(r.Name)
	for _, p := range list {
		if p.IBAN == iban {
			known, own = true, p.Own
			if name == "" {
				name = p.Name
			}
		}
	}
	if name == "" {
		return transferResult{}, &payError{400, "Payee name is missing", nil}
	}
	// Your choice: everyone in your address book (bunq history and the phone's contacts) counts as
	// known. The phone's contacts cannot be checked here, so this trusts the phone, which already
	// needs its token and the PIN; the daily limit still applies.
	if r.Contact && !own {
		known = true
	}

	today := time.Now().In(amsterdam).Format("2006-01-02")
	var spent int64
	for _, e := range ledger {
		if e.Day == today && e.Mode == "paid" && !e.ownTransfer() {
			spent += e.Cents
		}
	}
	limit := int64(s.cfg.DailyLimit) * 100

	mode := "draft"
	reason, reasonArgs := "new payee", []any(nil)
	switch {
	case own:
		mode = "paid"
	case known && spent+c <= limit:
		mode = "paid"
	case known:
		reason, reasonArgs = "over the daily limit (€ %s paid today)", []any{euro(spent)}
	}

	alias := map[string]any{"type": "IBAN", "value": iban, "name": name}
	amount := map[string]any{"value": euro(c), "currency": from.Balance.Currency}
	var resp []map[string]json.RawMessage
	if mode == "paid" {
		resp, err = s.bunq.call("POST", fmt.Sprintf("/user/{user}/monetary-account/%d/payment", from.ID),
			map[string]any{"amount": amount, "counterparty_alias": alias, "description": desc}, r.Idem)
	} else {
		resp, err = s.bunq.call("POST", fmt.Sprintf("/user/{user}/monetary-account/%d/draft-payment", from.ID),
			map[string]any{"entries": []any{map[string]any{"amount": amount, "counterparty_alias": alias, "description": desc}},
				"number_of_required_accepts": 1}, r.Idem)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "transfer", mode, "failed:", err)
		var be *bunqError
		if errors.As(err, &be) && be.Status < 500 {
			return transferResult{}, &payError{400, "bunq refused: %s", []any{be.Msg}}
		}
		return transferResult{}, &payError{502, "Bank not reachable; check in the bunq app whether it went through", nil}
	}
	id := firstID(resp)
	msg := tr(lang, "Paid")
	if own {
		msg = tr(lang, "Transferred to your own account")
	}
	if mode == "draft" {
		msg = tr(lang, "Prepared (%s). Approve it in the bunq app.", tr(lang, reason, reasonArgs...))
	}
	who := "own"
	if !own {
		who = maskIBAN(iban)
	}
	ledger = append(ledger, ledgerEntry{Day: today, Cents: c, IBAN: who, ID: id, Idem: r.Idem, Mode: mode,
		Time: time.Now().In(amsterdam).Format("15:04:05"), Result: msg})
	if err := s.writeLedger(ledger); err != nil {
		fmt.Fprintln(os.Stderr, "ledger:", err)
	}
	fmt.Fprintf(os.Stderr, "transfer %s: %s EUR from account %d to %s (bunq id %d)\n", mode, euro(c), from.ID, who, id)
	return transferResult{Mode: mode, ID: id, Message: msg}, nil
}

func (e ledgerEntry) ownTransfer() bool { return e.IBAN == "own" }

func maskIBAN(iban string) string {
	if len(iban) < 8 {
		return "…"
	}
	return iban[:4] + "…" + iban[len(iban)-4:]
}

// firstID finds the id of what bunq created: {"Id":{"id":1}} or an object with a top-level "id".
func firstID(resp []map[string]json.RawMessage) int64 {
	for _, item := range resp {
		for _, raw := range item {
			var v struct {
				ID int64 `json:"id"`
			}
			if json.Unmarshal(raw, &v) == nil && v.ID != 0 {
				return v.ID
			}
		}
	}
	return 0
}

// canPay: payments on, and a current or joint account (savings and currency accounts only read).
func (s *server) canPay(a account) bool {
	return s.cfg.Payments && (a.Kind == "bank" || a.Kind == "joint")
}

// matchAmong looks among the holder's own payees first and only then among everyone's,
// so "naar Piet" from a private account finds your Piet and not a supplier of the company.
func matchAmong(p *transferProposal, mine, all []payee) {
	q := *p
	matchPayee(p, mine)
	if p.IBAN == "" && len(p.Candidates) == 0 && len(mine) != len(all) {
		*p = q
		matchPayee(p, all)
	}
}

func words(s string) []string {
	return strings.FieldsFunc(fold(s), func(r rune) bool { return r == ' ' || r == '.' || r == ',' || r == '-' || r == '\'' })
}

// nameMatch: 2 = the spoken name is in the stored one ("anouk" in "Anouk de Vries");
// 1 = only the same surname and first initial ("Anouk de Vries" ~ "A. de Vries", which is how banks
// often store a name, but also fits a parent with the same initial); 0 = no match.
func nameMatch(spoken, stored string) int {
	want, n := fold(spoken), fold(stored)
	if want == "" {
		return 0
	}
	if n == want || strings.HasPrefix(n, want) || strings.Contains(n, " "+want) {
		return 2
	}
	sw, nw := words(spoken), words(stored)
	if len(sw) < 2 || len(nw) < 2 {
		return 0
	}
	// surname = everything after the first word ("de vries"), compared without spaces
	sur := func(w []string) string { return strings.Join(w[1:], "") }
	if sur(sw) == sur(nw) && sw[0][0] == nw[0][0] {
		return 1
	}
	return 0
}
