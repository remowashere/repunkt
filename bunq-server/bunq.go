package main

// A small hand-written client for the bunq public API (v1), read-only for now.
//
// bunq needs three steps before the first real call:
//   1. POST /installation   our RSA public key in, an installation token out
//   2. POST /device-server  registers the API key for this device; bunq ties it to the calling IP
//   3. POST /session-server a session token and the user id
// Steps 1 and 2 are done once and kept in the data directory (bunq allows only a few
// installations a day). Sessions are renewed when bunq says they expired.

import (
	"bytes"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	bunqProduction = "https://api.bunq.com/v1"
	bunqSandbox    = "https://public-api.sandbox.bunq.com/v1"
)

type bunq struct {
	base    string
	apiKey  string
	dataDir string
	http    *http.Client

	mu    sync.Mutex
	state bunqState
	key   *rsa.PrivateKey
}

// bunqState is what we keep on disk (mode 0600). It holds tokens, never the API key itself.
type bunqState struct {
	Base              string `json:"base"`
	KeyHash           string `json:"key_hash"` // sha256 of the API key, to notice a new key
	PrivateKeyPEM     string `json:"private_key"`
	InstallationToken string `json:"installation_token"`
	ServerPublicKey   string `json:"server_public_key"`
	DeviceID          int64  `json:"device_id"`
	SessionToken      string `json:"session_token"`
	UserID            int64  `json:"user_id"`
	UserName          string `json:"user_name"`
}

type bunqError struct {
	Status int
	Msg    string
}

func (e *bunqError) Error() string { return fmt.Sprintf("bunq %d: %s", e.Status, e.Msg) }

func newBunq(base, apiKey, dataDir string) (*bunq, error) {
	b := &bunq{base: strings.TrimRight(base, "/"), apiKey: strings.TrimSpace(apiKey), dataDir: dataDir,
		http: &http.Client{Timeout: 30 * time.Second}}
	if b.apiKey == "" {
		return nil, errors.New("no bunq API key")
	}
	raw, err := os.ReadFile(b.statePath())
	if err == nil {
		_ = json.Unmarshal(raw, &b.state)
	}
	sum := sha256.Sum256([]byte(b.apiKey))
	if b.state.Base != b.base || b.state.KeyHash != hex.EncodeToString(sum[:]) {
		// other environment or a new API key: start over
		b.state = bunqState{Base: b.base, KeyHash: hex.EncodeToString(sum[:])}
	}
	if b.state.PrivateKeyPEM != "" {
		blk, _ := pem.Decode([]byte(b.state.PrivateKeyPEM))
		if blk != nil {
			if k, err := x509.ParsePKCS1PrivateKey(blk.Bytes); err == nil {
				b.key = k
			}
		}
	}
	return b, nil
}

func (b *bunq) statePath() string { return filepath.Join(b.dataDir, "bunq-state.json") }

func (b *bunq) save() error {
	raw, _ := json.MarshalIndent(b.state, "", "  ")
	tmp := b.statePath() + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, b.statePath())
}

// ensure runs whichever of installation, device and session is still missing.
func (b *bunq) ensure() error {
	if b.key == nil {
		k, err := rsa.GenerateKey(rand.Reader, 2048)
		if err != nil {
			return err
		}
		b.key = k
		b.state.PrivateKeyPEM = string(pem.EncodeToMemory(&pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(k)}))
		b.state.InstallationToken, b.state.DeviceID, b.state.SessionToken = "", 0, ""
	}
	if b.state.InstallationToken == "" {
		pub, err := x509.MarshalPKIXPublicKey(&b.key.PublicKey)
		if err != nil {
			return err
		}
		pubPEM := string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: pub}))
		resp, err := b.do("POST", "/installation", map[string]any{"client_public_key": pubPEM}, "")
		if err != nil {
			return fmt.Errorf("installation: %w", err)
		}
		for _, item := range resp {
			if t, ok := item["Token"]; ok {
				var v struct {
					Token string `json:"token"`
				}
				_ = json.Unmarshal(t, &v)
				b.state.InstallationToken = v.Token
			}
			if s, ok := item["ServerPublicKey"]; ok {
				var v struct {
					Key string `json:"server_public_key"`
				}
				_ = json.Unmarshal(s, &v)
				b.state.ServerPublicKey = v.Key
			}
		}
		if b.state.InstallationToken == "" {
			return errors.New("installation: no token in answer")
		}
		b.state.DeviceID, b.state.SessionToken = 0, ""
		if err := b.save(); err != nil {
			return err
		}
	}
	if b.state.DeviceID == 0 {
		// No permitted_ips: bunq then ties the key to the IP this call comes from.
		resp, err := b.do("POST", "/device-server", map[string]any{"description": "repunkt-bunq", "secret": b.apiKey}, b.state.InstallationToken)
		if err != nil {
			return fmt.Errorf("device-server: %w", err)
		}
		for _, item := range resp {
			if raw, ok := item["Id"]; ok {
				var v struct {
					ID int64 `json:"id"`
				}
				_ = json.Unmarshal(raw, &v)
				b.state.DeviceID = v.ID
			}
		}
		if b.state.DeviceID == 0 {
			return errors.New("device-server: no id in answer")
		}
		if err := b.save(); err != nil {
			return err
		}
	}
	if b.state.SessionToken == "" {
		resp, err := b.do("POST", "/session-server", map[string]any{"secret": b.apiKey}, b.state.InstallationToken)
		if err != nil {
			return fmt.Errorf("session-server: %w", err)
		}
		for _, item := range resp {
			for k, raw := range item {
				switch k {
				case "Token":
					var v struct {
						Token string `json:"token"`
					}
					_ = json.Unmarshal(raw, &v)
					b.state.SessionToken = v.Token
				case "UserPerson", "UserCompany", "UserApiKey", "UserLight":
					var v struct {
						ID          int64  `json:"id"`
						DisplayName string `json:"display_name"`
					}
					_ = json.Unmarshal(raw, &v)
					b.state.UserID, b.state.UserName = v.ID, v.DisplayName
				}
			}
		}
		if b.state.SessionToken == "" || b.state.UserID == 0 {
			return errors.New("session-server: no token or user in answer")
		}
		if err := b.save(); err != nil {
			return err
		}
	}
	return nil
}

// get does an authenticated GET and renews the session once if it expired.
func (b *bunq) get(path string) ([]map[string]json.RawMessage, error) {
	return b.call("GET", path, nil, "")
}

// call does an authenticated request and renews the session once if it expired. A request that bunq
// refused with 401/403 was not carried out, so repeating it (also a POST) is safe; idem, when set, is
// sent as X-Bunq-Client-Idempotency-Key so bunq itself never carries out the same POST twice.
func (b *bunq) call(method, path string, body any, idem string) ([]map[string]json.RawMessage, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	for attempt := 0; ; attempt++ {
		if err := b.ensure(); err != nil {
			return nil, err
		}
		p := strings.ReplaceAll(path, "{user}", strconv.FormatInt(b.state.UserID, 10))
		resp, err := b.doIdem(method, p, body, b.state.SessionToken, idem)
		var be *bunqError
		if attempt == 0 && errors.As(err, &be) && (be.Status == 401 || be.Status == 403) {
			b.state.SessionToken = "" // expired or logged out: new session, then retry once
			continue
		}
		return resp, err
	}
}

func (b *bunq) do(method, path string, body any, token string) ([]map[string]json.RawMessage, error) {
	return b.doIdem(method, path, body, token, "")
}

func (b *bunq) doIdem(method, path string, body any, token, idem string) ([]map[string]json.RawMessage, error) {
	var raw []byte
	if body != nil {
		raw, _ = json.Marshal(body)
	}
	req, err := http.NewRequest(method, b.base+path, bytes.NewReader(raw))
	if err != nil {
		return nil, err
	}
	rid := make([]byte, 16)
	_, _ = rand.Read(rid)
	req.Header.Set("User-Agent", "repunkt-bunq/0.1")
	req.Header.Set("Cache-Control", "no-cache")
	req.Header.Set("X-Bunq-Client-Request-Id", hex.EncodeToString(rid))
	req.Header.Set("X-Bunq-Language", "nl_NL")
	req.Header.Set("X-Bunq-Region", "nl_NL")
	req.Header.Set("X-Bunq-Geolocation", "0 0 0 0 000")
	if token != "" {
		req.Header.Set("X-Bunq-Client-Authentication", token)
	}
	if idem != "" {
		req.Header.Set("X-Bunq-Client-Idempotency-Key", idem)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
		// bunq signs the body only: SHA-256, RSA PKCS#1 v1.5, base64
		h := sha256.Sum256(raw)
		sig, err := rsa.SignPKCS1v15(rand.Reader, b.key, crypto.SHA256, h[:])
		if err != nil {
			return nil, err
		}
		req.Header.Set("X-Bunq-Client-Signature", base64.StdEncoding.EncodeToString(sig))
	}
	res, err := b.http.Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, 4<<20))
	if err != nil {
		return nil, err
	}
	var out struct {
		Response []map[string]json.RawMessage `json:"Response"`
		Error    []struct {
			Description string `json:"error_description"`
		} `json:"Error"`
	}
	_ = json.Unmarshal(data, &out)
	if res.StatusCode >= 300 {
		msg := res.Status
		if len(out.Error) > 0 {
			msg = out.Error[0].Description
		}
		return nil, &bunqError{Status: res.StatusCode, Msg: msg}
	}
	return out.Response, nil
}

// --- what the phone gets

type money struct {
	Value    string `json:"value"`
	Currency string `json:"currency"`
}

type account struct {
	ID       int64  `json:"id"`
	Kind     string `json:"kind"` // bank, joint, savings, external, externalsavings
	Name     string `json:"name"`
	IBAN     string `json:"iban"`
	Balance  money  `json:"balance"`
	Status   string `json:"status"`
	CanPay   bool   `json:"can_pay"`
	HolderID int64  `json:"holder_id"` // the bunq user the account belongs to (you, or a company you manage)
	Holder   string `json:"holder"`    // its name
	Own      bool   `json:"own"`       // held by the API key's own user (private and joint)
	Shared   bool   `json:"shared"`    // shared with someone else (joint account, or savings held together)
}

// kindRank orders accounts within one holder: current accounts first, then savings and currencies.
func kindRank(k string) int {
	for i, v := range []string{"bank", "joint", "savings", "external", "externalsavings"} {
		if v == k {
			return i
		}
	}
	return 9
}

type tx struct {
	ID          int64  `json:"id"`
	Date        string `json:"date"`
	Amount      money  `json:"amount"`
	Counterpart string `json:"counterpart"`
	IBAN        string `json:"iban,omitempty"`
	Description string `json:"description"`
	Type        string `json:"type"`
}

func (b *bunq) accounts() ([]account, error) {
	resp, err := b.get("/user/{user}/monetary-account?count=200")
	if err != nil {
		return nil, err
	}
	var out []account
	for _, item := range resp {
		for k, raw := range item {
			if !strings.HasPrefix(k, "MonetaryAccount") {
				continue
			}
			var v struct {
				ID          int64  `json:"id"`
				UserID      int64  `json:"user_id"`
				Description string `json:"description"`
				DisplayName string `json:"display_name"`
				Status      string `json:"status"`
				Balance     money  `json:"balance"`
				Alias       []struct {
					Type  string `json:"type"`
					Value string `json:"value"`
				} `json:"alias"`
			}
			if json.Unmarshal(raw, &v) != nil || v.Status != "ACTIVE" {
				continue // cancelled, frozen or never accepted: not for the phone
			}
			a := account{ID: v.ID, Kind: strings.ToLower(strings.TrimPrefix(k, "MonetaryAccount")), Name: v.Description,
				Balance: v.Balance, Status: v.Status, HolderID: v.UserID, Holder: v.DisplayName}
			if a.HolderID == 0 {
				a.HolderID = b.state.UserID
			}
			if a.HolderID == b.state.UserID {
				// own accounts: one group under your own name; "X & Y" marks one held together
				a.Own, a.Holder = true, b.state.UserName
				a.Shared = a.Kind == "joint" || (v.DisplayName != "" && v.DisplayName != b.state.UserName)
			}
			if a.Name == "" {
				a.Name = v.DisplayName
			}
			for _, al := range v.Alias {
				if al.Type == "IBAN" {
					a.IBAN = al.Value
				}
			}
			out = append(out, a)
		}
	}
	// own accounts first, then the companies by name; within a holder by kind, then oldest first
	sort.SliceStable(out, func(i, j int) bool {
		x, y := out[i], out[j]
		if x.Own != y.Own {
			return x.Own
		}
		if x.Holder != y.Holder {
			return strings.ToLower(x.Holder) < strings.ToLower(y.Holder)
		}
		if kindRank(x.Kind) != kindRank(y.Kind) {
			return kindRank(x.Kind) < kindRank(y.Kind)
		}
		return x.ID < y.ID // oldest first: usually the main account
	})
	return out, nil
}

// payments: newest first, 20 per page; olderID 0 = from the newest.
func (b *bunq) payments(accountID, olderID int64) ([]tx, error) {
	return b.paymentsN(accountID, olderID, 20)
}

// paymentsN: like payments, with a page size of up to 200.
func (b *bunq) paymentsN(accountID, olderID int64, count int) ([]tx, error) {
	p := fmt.Sprintf("/user/{user}/monetary-account/%d/payment?count=%d", accountID, count)
	if olderID > 0 {
		p += fmt.Sprintf("&older_id=%d", olderID)
	}
	resp, err := b.get(p)
	if err != nil {
		return nil, err
	}
	var out []tx
	for _, item := range resp {
		raw, ok := item["Payment"]
		if !ok {
			continue
		}
		var v struct {
			ID          int64  `json:"id"`
			Created     string `json:"created"`
			Amount      money  `json:"amount"`
			Description string `json:"description"`
			Type        string `json:"type"`
			Counter     struct {
				IBAN        string `json:"iban"`
				DisplayName string `json:"display_name"`
			} `json:"counterparty_alias"`
		}
		if json.Unmarshal(raw, &v) != nil {
			continue
		}
		date := v.Created
		if len(date) >= 16 {
			date = date[:16] // "2026-12-21 18:05"
		}
		out = append(out, tx{ID: v.ID, Date: date, Amount: v.Amount, Counterpart: v.Counter.DisplayName,
			IBAN: v.Counter.IBAN, Description: v.Description, Type: v.Type})
	}
	return out, nil
}
