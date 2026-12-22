package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

// A fake Homey: two "Achterdeur" devices (lock and light), an alarm, a flow, and a TV (not allowed).
func fakeHomey(t *testing.T) (*httptest.Server, *[]string) {
	var mu sync.Mutex
	calls := []string{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer k" {
			w.WriteHeader(401)
			return
		}
		switch r.URL.Path {
		case "/api/manager/zones/zone/":
			w.Write([]byte(`{"z1":{"name":"Tuin"},"z2":{"name":"Keuken"}}`))
		case "/api/manager/devices/device/":
			w.Write([]byte(`{
			"lock1":{"id":"lock1","name":"Achterdeur","zone":"z2","class":"lock","capabilities":["locked"],"capabilitiesObj":{"locked":{"value":true}}},
			"lamp1":{"id":"lamp1","name":"Achterdeur","zone":"z1","class":"light","capabilities":["onoff","dim"],"capabilitiesObj":{"onoff":{"value":false}}},
			"alarm":{"id":"alarm","name":"Woning","zone":"z2","class":"homealarm","capabilities":["homealarm_state"],"capabilitiesObj":{"homealarm_state":{"value":"armed"}}},
			"tv":{"id":"tv","name":"TV","zone":"z2","class":"tv","capabilities":["onoff"]},
			"sock":{"id":"sock","name":"Wasmachine","zone":"z2","class":"socket","capabilities":["onoff","locked"]}}`))
		case "/api/manager/flow/flow/":
			w.Write([]byte(`{"f1":{"id":"f1","name":"Nachtstand","enabled":true},"f2":{"id":"f2","name":"Oud","enabled":false}}`))
		case "/api/manager/flow/advancedflow/":
			w.WriteHeader(404)
		default:
			var b map[string]any
			_ = json.NewDecoder(r.Body).Decode(&b)
			mu.Lock()
			calls = append(calls, r.Method+" "+r.URL.Path+" "+toJSON(b))
			mu.Unlock()
		}
	}))
	t.Cleanup(srv.Close)
	return srv, &calls
}

func toJSON(v any) string { b, _ := json.Marshal(v); return string(b) }

func TestHomeFlow(t *testing.T) {
	srv, calls := fakeHomey(t)
	h := newHomey(srv.URL, "k")
	ctx := context.Background()

	st, isErr := h.status(ctx)
	if isErr || strings.Contains(st, `"tv"`) || !strings.Contains(st, "lock1") || !strings.Contains(st, "Nachtstand") || strings.Contains(st, "Oud") {
		t.Fatalf("status: %s", st)
	}
	if strings.Contains(st, `"locked"`) && strings.Count(st, `"locked"`) > 1 {
		t.Fatalf("socket child lock must not be offered: %s", st)
	}
	// not allowed / wrong
	for _, bad := range []string{
		`{"actions":[{"device":"tv","do":"on"}]}`,
		`{"actions":[{"device":"sock","do":"unlock"}]}`,
		`{"actions":[{"device":"lamp1","do":"unlock"}]}`,
		`{"actions":[{"flow":"f2","do":"start"}]}`,
		`{"actions":[{"device":"lamp1","do":"dim","level":0}]}`,
		`{"actions":[]}`,
	} {
		var raw any
		json.Unmarshal([]byte(bad), &raw)
		if p, _, isErr := h.propose(ctx, raw); p != nil || !isErr {
			t.Fatalf("should refuse %s", bad)
		}
	}
	var raw any
	json.Unmarshal([]byte(`{"actions":[{"device":"lock1","do":"unlock"},{"device":"lamp1","do":"dim","level":40},{"device":"alarm","do":"disarm"},{"flow":"f1","do":"start"}]}`), &raw)
	p, _, isErr := h.propose(ctx, raw)
	if isErr || p == nil {
		t.Fatal("proposal refused")
	}
	want := "Achterdeur (Keuken) ONTGRENDELEN\nAchterdeur (Tuin) op 40%\nAlarm Woning (Keuken) UIT\nFlow starten: Nachtstand"
	if p.Text != want {
		t.Fatalf("text %q", p.Text)
	}
	if len(*calls) != 0 {
		t.Fatal("nothing may run before confirm")
	}
	res, err := h.confirm(ctx, p.ID)
	if err != nil || strings.Count(res, "✓") != 4 {
		t.Fatalf("confirm: %v %s", err, res)
	}
	got := strings.Join(*calls, "\n")
	for _, w := range []string{
		`PUT /api/manager/devices/device/lock1/capability/locked {"value":false}`,
		`PUT /api/manager/devices/device/lamp1/capability/dim {"value":0.4}`,
		`PUT /api/manager/devices/device/alarm/capability/homealarm_state {"value":"disarmed"}`,
		`POST /api/manager/flow/flow/f1/trigger null`,
	} {
		if !strings.Contains(got, w) {
			t.Fatalf("missing %s in\n%s", w, got)
		}
	}
	if _, err := h.confirm(ctx, p.ID); err == nil {
		t.Fatal("a proposal must run only once")
	}
}
