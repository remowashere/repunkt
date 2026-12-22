package main

// Home control through Homey's local API. Claude can look things up (home_status) and propose actions
// (home_propose), but never carry one out: a proposal is stored here with a random id and shown on the
// phone; only the phone's POST /v1/home/confirm, after the user pressed Punkt, runs it. Proposals are
// single use and expire after a minute. The text the user confirms is written by this server from the
// device names, not by Claude, so it always says what will really happen.
//
// What can be controlled is fixed here, whatever the Homey key allows: lights and sockets (on/off, dim),
// locks (lock/unlock), alarms (armed/disarmed/partially armed) and flows (start).

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/anthropics/anthropic-sdk-go/v2"
)

const (
	homeStatusTool  = "home_status"
	homeProposeTool = "home_propose"
	proposalTTL     = 60 * time.Second
	maxActions      = 6
)

type homey struct {
	url, key string
	http     *http.Client

	mu      sync.Mutex
	cache   *homeCatalog
	cacheAt time.Time
	pending map[string]*proposal
}

func newHomey(url, key string) *homey {
	if url == "" || key == "" {
		return nil
	}
	return &homey{url: strings.TrimRight(url, "/"), key: key, http: &http.Client{Timeout: 10 * time.Second},
		pending: map[string]*proposal{}}
}

// ---------- what exists ----------

type homeDevice struct {
	ID    string         `json:"id"`
	Name  string         `json:"name"`
	Zone  string         `json:"zone"`
	Class string         `json:"class"`
	State map[string]any `json:"state"`
	can   map[string]bool
}

type homeFlow struct {
	ID, Name string
	advanced bool
}

type homeCatalog struct {
	devices map[string]*homeDevice
	flows   map[string]*homeFlow
}

// which classes may do what
func allowed(class string) []string {
	switch class {
	case "light", "socket":
		return []string{"onoff", "dim"}
	case "lock":
		return []string{"locked"}
	case "homealarm":
		return []string{"homealarm_state"}
	}
	return nil
}

func (h *homey) get(ctx context.Context, path string, v any) error {
	req, _ := http.NewRequestWithContext(ctx, "GET", h.url+path, nil)
	req.Header.Set("Authorization", "Bearer "+h.key)
	resp, err := h.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return fmt.Errorf("homey %s: HTTP %d", path, resp.StatusCode)
	}
	return json.NewDecoder(io.LimitReader(resp.Body, 8<<20)).Decode(v)
}

// catalog reads devices, zones and flows; fresh = always read again (for current states).
func (h *homey) catalog(ctx context.Context, fresh bool) (*homeCatalog, error) {
	h.mu.Lock()
	if !fresh && h.cache != nil && time.Since(h.cacheAt) < 30*time.Second {
		c := h.cache
		h.mu.Unlock()
		return c, nil
	}
	h.mu.Unlock()

	var zones map[string]struct{ Name string }
	if err := h.get(ctx, "/api/manager/zones/zone/", &zones); err != nil {
		return nil, err
	}
	var devs map[string]struct {
		ID              string
		Name            string
		Zone            string
		Class           string
		Capabilities    []string
		CapabilitiesObj map[string]struct{ Value any }
		Ready           bool
		Available       bool
	}
	if err := h.get(ctx, "/api/manager/devices/device/", &devs); err != nil {
		return nil, err
	}
	c := &homeCatalog{devices: map[string]*homeDevice{}, flows: map[string]*homeFlow{}}
	for _, d := range devs {
		caps := allowed(d.Class)
		if caps == nil {
			continue
		}
		hd := &homeDevice{ID: d.ID, Name: d.Name, Zone: zones[d.Zone].Name, Class: d.Class, State: map[string]any{}, can: map[string]bool{}}
		for _, want := range caps {
			for _, have := range d.Capabilities {
				if have == want {
					hd.can[want] = true
					if o, ok := d.CapabilitiesObj[want]; ok {
						hd.State[want] = o.Value
					}
				}
			}
		}
		if len(hd.can) > 0 {
			c.devices[d.ID] = hd
		}
	}
	for _, kind := range []struct {
		path string
		adv  bool
	}{{"/api/manager/flow/flow/", false}, {"/api/manager/flow/advancedflow/", true}} {
		var fl map[string]struct {
			ID, Name string
			Enabled  bool
		}
		if err := h.get(ctx, kind.path, &fl); err != nil {
			continue // advanced flows may not exist on older Homeys
		}
		for _, f := range fl {
			if f.Enabled {
				c.flows[f.ID] = &homeFlow{ID: f.ID, Name: f.Name, advanced: kind.adv}
			}
		}
	}
	h.mu.Lock()
	h.cache, h.cacheAt = c, time.Now()
	h.mu.Unlock()
	return c, nil
}

// ---------- tools for Claude ----------

func homeToolParams() []anthropic.BetaToolUnionParam {
	return []anthropic.BetaToolUnionParam{
		{OfTool: &anthropic.BetaToolParam{
			Name: homeStatusTool,
			Description: anthropic.String("List the user's smart-home devices you may control (lights, sockets, locks, alarms; " +
				"with id, name, room, type and current state) and their Homey flows. Call it before proposing an action, " +
				"and to answer questions like \"is the back door locked?\" or \"which lights are on?\"."),
			InputSchema: anthropic.BetaToolInputSchemaParam{Properties: map[string]any{}},
		}},
		{OfTool: &anthropic.BetaToolParam{
			Name: homeProposeTool,
			Description: anthropic.String("Propose one or more smart-home actions. Nothing happens yet: the phone shows the " +
				"proposal and the user must confirm it with a key press; only then it is carried out. Use ids from home_status. " +
				"Only propose what the user clearly asked for. If the request could mean several devices (the same name in " +
				"different rooms or of different types, e.g. a door lock and a door light, or a vague \"garden lights\"), do NOT " +
				"guess: ask which one, naming the candidates with their rooms. \"Open\" a door means unlock its lock. " +
				"After proposing, say in one short sentence what they are about to confirm; do not claim it is done."),
			InputSchema: anthropic.BetaToolInputSchemaParam{
				Properties: map[string]any{
					"actions": map[string]any{
						"type": "array", "maxItems": maxActions,
						"items": map[string]any{
							"type": "object",
							"properties": map[string]any{
								"device": map[string]any{"type": "string", "description": "Device id from home_status (not with flow)"},
								"flow":   map[string]any{"type": "string", "description": "Flow id from home_status, to start that flow"},
								"do": map[string]any{"type": "string",
									"enum":        []string{"on", "off", "dim", "lock", "unlock", "arm", "disarm", "arm_partial", "start"},
									"description": "on/off/dim for lights and sockets; lock/unlock for locks; arm/disarm/arm_partial (night mode) for alarms; start for flows"},
								"level": map[string]any{"type": "integer", "minimum": 1, "maximum": 100, "description": "Brightness in percent, with dim"},
							},
							"required": []string{"do"},
						},
					},
				},
				Required: []string{"actions"},
			},
		}},
	}
}

func (h *homey) status(ctx context.Context) (string, bool) {
	c, err := h.catalog(ctx, true)
	if err != nil {
		return "Homey is not reachable: " + err.Error(), true
	}
	type row struct {
		ID    string         `json:"id"`
		Name  string         `json:"name"`
		Room  string         `json:"room"`
		Type  string         `json:"type"`
		State map[string]any `json:"state"`
	}
	var rows []row
	for _, d := range c.devices {
		rows = append(rows, row{d.ID, d.Name, d.Zone, d.Class, d.State})
	}
	sort.Slice(rows, func(i, j int) bool { return rows[i].Room+rows[i].Name < rows[j].Room+rows[j].Name })
	type frow struct{ ID, Name string }
	var flows []frow
	for _, f := range c.flows {
		flows = append(flows, frow{f.ID, f.Name})
	}
	sort.Slice(flows, func(i, j int) bool { return flows[i].Name < flows[j].Name })
	b, _ := json.Marshal(map[string]any{"devices": rows, "flows": flows,
		"note": "dim is 0..1; homealarm_state is armed, disarmed or partially_armed; locked true = locked"})
	return string(b), false
}

// ---------- proposals ----------

type homeAction struct {
	Device string `json:"device,omitempty"`
	Flow   string `json:"flow,omitempty"`
	Do     string `json:"do"`
	Level  int    `json:"level,omitempty"`

	label  string
	path   string
	method string
	body   any
}

type proposal struct {
	ID      string
	Text    string // what the user confirms, written by the server
	Actions []homeAction
	Expires time.Time
}

// confirmView is what the phone gets with the answer.
type confirmView struct {
	ID      string `json:"id"`
	Text    string `json:"text"`
	Expires int    `json:"expires"` // seconds
}

func (h *homey) propose(ctx context.Context, raw any) (*proposal, string, bool) {
	var in struct {
		Actions []homeAction `json:"actions"`
	}
	b, _ := json.Marshal(raw)
	if err := json.Unmarshal(b, &in); err != nil || len(in.Actions) == 0 {
		return nil, "give at least one action", true
	}
	if len(in.Actions) > maxActions {
		return nil, fmt.Sprintf("at most %d actions at once", maxActions), true
	}
	c, err := h.catalog(ctx, false)
	if err != nil {
		return nil, "Homey is not reachable: " + err.Error(), true
	}
	var lines []string
	for i := range in.Actions {
		a := &in.Actions[i]
		if err := c.resolve(a); err != nil {
			return nil, err.Error(), true
		}
		lines = append(lines, a.label)
	}
	p := &proposal{ID: newID(), Text: strings.Join(lines, "\n"), Actions: in.Actions, Expires: time.Now().Add(proposalTTL)}
	h.mu.Lock()
	for id, old := range h.pending {
		if time.Now().After(old.Expires) {
			delete(h.pending, id)
		}
	}
	h.pending[p.ID] = p
	h.mu.Unlock()
	return p, "Proposal shown on the phone, waiting for the user to confirm it with a key press. It is NOT done yet.", false
}

func where(d *homeDevice) string {
	if d.Zone == "" || strings.EqualFold(d.Zone, d.Name) {
		return d.Name
	}
	return d.Name + " (" + d.Zone + ")"
}

// resolve checks an action against the catalogue and fills in its label and Homey call.
func (c *homeCatalog) resolve(a *homeAction) error {
	if a.Flow != "" {
		f := c.flows[a.Flow]
		if f == nil {
			return fmt.Errorf("unknown flow %q; use an id from home_status", a.Flow)
		}
		if a.Do != "start" {
			return errors.New("flows can only be started (do: start)")
		}
		a.label = "Flow starten: " + f.Name
		a.method = "POST"
		if f.advanced {
			a.path = "/api/manager/flow/advancedflow/" + f.ID + "/trigger"
		} else {
			a.path = "/api/manager/flow/flow/" + f.ID + "/trigger"
		}
		return nil
	}
	d := c.devices[a.Device]
	if d == nil {
		return fmt.Errorf("unknown device %q; use an id from home_status", a.Device)
	}
	set := func(cap string, v any, label string) error {
		if !d.can[cap] {
			return fmt.Errorf("%s cannot do %q", d.Name, a.Do)
		}
		a.method, a.path, a.body, a.label = "PUT", "/api/manager/devices/device/"+d.ID+"/capability/"+cap, map[string]any{"value": v}, label
		return nil
	}
	n := where(d)
	switch a.Do {
	case "on":
		return set("onoff", true, n+" aan")
	case "off":
		return set("onoff", false, n+" uit")
	case "dim":
		if a.Level < 1 || a.Level > 100 {
			return errors.New("dim needs a level of 1 to 100")
		}
		return set("dim", float64(a.Level)/100, fmt.Sprintf("%s op %d%%", n, a.Level))
	case "lock":
		return set("locked", true, n+" op slot")
	case "unlock":
		return set("locked", false, n+" ONTGRENDELEN")
	case "arm":
		return set("homealarm_state", "armed", "Alarm "+n+" AAN")
	case "disarm":
		return set("homealarm_state", "disarmed", "Alarm "+n+" UIT")
	case "arm_partial":
		return set("homealarm_state", "partially_armed", "Alarm "+n+" nachtstand")
	}
	return fmt.Errorf("unknown action %q", a.Do)
}

// confirm runs a pending proposal once. The result lines say per action whether it worked.
func (h *homey) confirm(ctx context.Context, id string) (string, error) {
	h.mu.Lock()
	p := h.pending[id]
	delete(h.pending, id)
	h.mu.Unlock()
	if p == nil {
		return "", errors.New("unknown or already used")
	}
	if time.Now().After(p.Expires) {
		return "", errors.New("expired")
	}
	var out []string
	for _, a := range p.Actions {
		var body io.Reader
		if a.body != nil {
			b, _ := json.Marshal(a.body)
			body = bytes.NewReader(b)
		}
		req, _ := http.NewRequestWithContext(ctx, a.method, h.url+a.path, body)
		req.Header.Set("Authorization", "Bearer "+h.key)
		if body != nil {
			req.Header.Set("Content-Type", "application/json")
		}
		resp, err := h.http.Do(req)
		ok := err == nil && resp.StatusCode/100 == 2
		if resp != nil {
			resp.Body.Close()
		}
		mark := "✓ "
		if !ok {
			mark = "✗ "
		}
		out = append(out, mark+a.label)
	}
	h.mu.Lock()
	h.cache = nil // states changed
	h.mu.Unlock()
	return strings.Join(out, "\n"), nil
}

func (h *homey) cancel(id string) {
	h.mu.Lock()
	delete(h.pending, id)
	h.mu.Unlock()
}
