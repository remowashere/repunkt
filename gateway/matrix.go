package main

import (
	"context"
	"encoding/json"
	"fmt"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/rs/zerolog"
	_ "go.mau.fi/util/dbutil/litestream" // registers the sqlite3 driver "sqlite3-fk-wal"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/crypto/cryptohelper"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"
)

// room is what the phone sees in its chat list. Readable content (last message) lives in memory only.
type room struct {
	ID       id.RoomID `json:"id"`
	Name     string    `json:"name"`
	Service  string    `json:"service"` // signal, telegram, ... or "" (no bridge)
	Preview  string    `json:"preview"`
	TS       int64     `json:"ts"`
	Unread   int       `json:"unread"`
	explicit bool      // name from m.room.name (otherwise derived from members)
}

type gateway struct {
	cfg    config
	log    zerolog.Logger
	cli    *mautrix.Client
	crypto *cryptohelper.CryptoHelper

	mu      sync.Mutex
	rooms   map[id.RoomID]*room
	unread  map[id.RoomID]int // kept separately: a sync may mention a room before it is loaded
	version int64             // increases with every change
	changed chan struct{}     // closed and replaced on every change (for /wait)
}

var bridgeTypes = []event.Type{
	{Type: "m.bridge", Class: event.StateEventType},
	{Type: "uk.half-shot.bridge", Class: event.StateEventType},
}

func newGateway(c config) (*gateway, error) {
	s, err := readSession(c)
	if err != nil {
		return nil, err
	}
	if c.PickleKey == "" {
		return nil, fmt.Errorf("MP02GW_PICKLE_KEY is missing")
	}
	hs := c.Homeserver
	if hs == "" {
		hs = s.Homeserver
	}
	cli, err := mautrix.NewClient(hs, s.UserID, s.AccessToken)
	if err != nil {
		return nil, err
	}
	cli.DeviceID = s.DeviceID
	log := logger(c)
	cli.Log = log
	ch, err := cryptohelper.NewCryptoHelper(cli, []byte(c.PickleKey), c.cryptoPath())
	if err != nil {
		return nil, err
	}
	g := &gateway{cfg: c, log: log, cli: cli, crypto: ch, rooms: map[id.RoomID]*room{}, unread: map[id.RoomID]int{}, changed: make(chan struct{})}
	ch.DecryptErrorCallback = func(evt *event.Event, err error) {
		log.Debug().Err(err).Stringer("room", evt.RoomID).Stringer("event", evt.ID).Msg("cannot decrypt (no key yet)")
	}
	if err := ch.Init(context.Background()); err != nil {
		return nil, fmt.Errorf("crypto: %w", err)
	}
	cli.Crypto = ch

	syncer := cli.Syncer.(*mautrix.DefaultSyncer)
	syncer.OnSync(g.onSync)
	syncer.OnEventType(event.StateRoomName, g.onName)
	for _, t := range bridgeTypes {
		syncer.OnEventType(t, g.onBridge)
	}
	syncer.OnEventType(event.EventMessage, g.onMessage) // decrypted messages arrive here too
	return g, nil
}

// start loads all chats once and then keeps syncing.
func (g *gateway) start(ctx context.Context) error {
	if err := g.loadRooms(ctx); err != nil {
		return err
	}
	go func() {
		for ctx.Err() == nil {
			if err := g.cli.SyncWithContext(ctx); err != nil && ctx.Err() == nil {
				g.log.Warn().Err(err).Msg("sync stopped, retrying in 10 s")
				time.Sleep(10 * time.Second)
			}
		}
	}()
	return nil
}

func (g *gateway) loadRooms(ctx context.Context) error {
	joined, err := g.cli.JoinedRooms(ctx)
	if err != nil {
		return err
	}
	sem := make(chan struct{}, 4)
	var wg sync.WaitGroup
	for _, rid := range joined.JoinedRooms {
		wg.Add(1)
		sem <- struct{}{}
		go func(rid id.RoomID) {
			defer wg.Done()
			defer func() { <-sem }()
			g.loadRoom(ctx, rid)
		}(rid)
	}
	wg.Wait()
	g.log.Info().Int("rooms", len(joined.JoinedRooms)).Int("shown", len(g.list())).Msg("chats loaded")
	return nil
}

func (g *gateway) loadRoom(ctx context.Context, rid id.RoomID) {
	state, err := g.cli.State(ctx, rid)
	if err != nil {
		g.log.Warn().Err(err).Stringer("room", rid).Msg("fetching room state failed")
		return
	}
	r := &room{ID: rid}
	if ev := state[event.StateRoomName][""]; ev != nil {
		if n, _ := ev.Content.Raw["name"].(string); n != "" {
			r.Name, r.explicit = n, true
		}
	}
	for _, t := range bridgeTypes {
		for _, ev := range state[t] {
			if s := protocolOf(ev.Content.Raw); s != "" {
				r.Service = s
			}
		}
	}
	if !r.explicit {
		r.Name = g.memberName(state)
	}
	// last message for the list
	if msgs, err := g.cli.Messages(ctx, rid, "", "", mautrix.DirectionBackward, nil, 10); err == nil {
		for _, ev := range msgs.Chunk {
			if m, ok := g.render(ctx, ev); ok {
				r.Preview, r.TS = previewOf(m), m.TS
				break
			}
		}
	}
	g.mu.Lock()
	g.rooms[rid] = r
	g.mu.Unlock()
}

func protocolOf(raw map[string]any) string {
	if p, ok := raw["protocol"].(map[string]any); ok {
		if s, _ := p["id"].(string); s != "" {
			return s
		}
	}
	return ""
}

// memberName: names of the other members (without ourselves and without bridge bots).
func (g *gateway) memberName(state mautrix.RoomStateMap) string {
	var names []string
	for key, ev := range state[event.StateMember] {
		if id.UserID(key) == g.cli.UserID {
			continue
		}
		mem := ev.Content.Raw
		if m, _ := mem["membership"].(string); m != "join" && m != "invite" {
			continue
		}
		if strings.HasSuffix(strings.SplitN(key, ":", 2)[0], "bot") {
			continue
		}
		n, _ := mem["displayname"].(string)
		if n == "" {
			n = key
		}
		names = append(names, n)
	}
	sort.Strings(names)
	if len(names) > 3 {
		names = append(names[:3], "…")
	}
	return strings.Join(names, ", ")
}

func (g *gateway) bump() {
	g.version++
	close(g.changed)
	g.changed = make(chan struct{})
}

func (g *gateway) onSync(ctx context.Context, resp *mautrix.RespSync, since string) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	for rid, jr := range resp.Rooms.Join {
		if jr.UnreadNotifications != nil {
			n := jr.UnreadNotifications.NotificationCount
			if g.unread[rid] != n {
				g.unread[rid] = n
				g.bump()
			}
		}
	}
	for rid := range resp.Rooms.Leave {
		delete(g.rooms, rid)
	}
	return true
}

func (g *gateway) onName(ctx context.Context, evt *event.Event) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if r := g.rooms[evt.RoomID]; r != nil {
		if n, _ := evt.Content.Raw["name"].(string); n != "" {
			r.Name, r.explicit = n, true
		}
	}
}

func (g *gateway) onBridge(ctx context.Context, evt *event.Event) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if r := g.rooms[evt.RoomID]; r != nil {
		if s := protocolOf(evt.Content.Raw); s != "" {
			r.Service = s
		}
	}
}

func (g *gateway) onMessage(ctx context.Context, evt *event.Event) {
	g.mu.Lock()
	r := g.rooms[evt.RoomID]
	g.mu.Unlock()
	if r == nil { // new room (e.g. just created by a bridge)
		g.loadRoom(ctx, evt.RoomID)
		g.mu.Lock()
		g.bump()
		g.mu.Unlock()
		return
	}
	m, ok := g.render(ctx, evt)
	if !ok {
		return
	}
	g.mu.Lock()
	if m.TS >= r.TS {
		r.Preview, r.TS = previewOf(m), m.TS
	}
	g.bump()
	g.mu.Unlock()
}

// list: visible chats, newest first. Without AllowAll only bridged chats.
func (g *gateway) list() []room {
	g.mu.Lock()
	defer g.mu.Unlock()
	out := make([]room, 0, len(g.rooms))
	for _, r := range g.rooms {
		if r.Service == "" && !g.cfg.AllowAll {
			continue
		}
		c := *r
		c.Unread = g.unread[r.ID]
		out = append(out, c)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].TS > out[j].TS })
	return out
}

func (g *gateway) allowed(rid id.RoomID) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	r := g.rooms[rid]
	return r != nil && (r.Service != "" || g.cfg.AllowAll)
}

// msg is one message as the phone gets it.
type msg struct {
	ID     id.EventID `json:"id"`
	TS     int64      `json:"ts"`
	From   string     `json:"from"`
	Own    bool       `json:"own"`
	Kind   string     `json:"kind"` // text, notice, emote, voice, audio, image, video, file, locked
	Body   string     `json:"body"`
	Media  string     `json:"media,omitempty"` // event id for /v1/media
	Size   int        `json:"size,omitempty"`
	Length int        `json:"length_ms,omitempty"`
}

func previewOf(m msg) string {
	switch m.Kind {
	case "voice":
		return "🎤 voice message"
	case "image":
		return "🖼 photo"
	case "video":
		return "🎞 video"
	case "file", "audio":
		return "📎 " + m.Body
	case "locked":
		return "🔒 (not readable yet)"
	}
	return m.Body
}

// render converts a (possibly encrypted) event. ok=false for anything that is not a message.
func (g *gateway) render(ctx context.Context, ev *event.Event) (msg, bool) {
	if ev.Type == event.EventEncrypted {
		_ = ev.Content.ParseRaw(ev.Type)
		dec, err := g.crypto.Decrypt(ctx, ev)
		if err != nil {
			if enc := ev.Content.AsEncrypted(); enc != nil {
				g.crypto.RequestSession(ctx, ev.RoomID, enc.SenderKey, enc.SessionID, ev.Sender, enc.DeviceID)
			}
			return msg{ID: ev.ID, TS: ev.Timestamp, From: g.displayName(ctx, ev.RoomID, ev.Sender), Own: ev.Sender == g.cli.UserID, Kind: "locked"}, true
		}
		ev = dec
	}
	if ev.Type != event.EventMessage {
		return msg{}, false
	}
	if ev.Content.Parsed == nil {
		_ = ev.Content.ParseRaw(ev.Type)
	}
	c := ev.Content.AsMessage()
	if c == nil || c.RelatesTo != nil && c.RelatesTo.Type == event.RelReplace {
		return msg{}, false // do not show edits separately
	}
	m := msg{ID: ev.ID, TS: ev.Timestamp, From: g.displayName(ctx, ev.RoomID, ev.Sender), Own: ev.Sender == g.cli.UserID, Body: c.Body}
	switch c.MsgType {
	case event.MsgText:
		m.Kind = "text"
	case event.MsgNotice:
		m.Kind = "notice"
	case event.MsgEmote:
		m.Kind = "emote"
	case event.MsgImage, event.MsgVideo, event.MsgFile, event.MsgAudio:
		m.Kind = strings.TrimPrefix(string(c.MsgType), "m.")
		if c.MsgType == event.MsgAudio && (c.MSC3245Voice != nil || ev.Content.Raw["org.matrix.msc3245.voice"] != nil) {
			m.Kind = "voice"
		}
		m.Media = string(ev.ID)
		if c.Info != nil {
			m.Size, m.Length = c.Info.Size, c.Info.Duration
		}
	default:
		m.Kind = "text"
	}
	return m, true
}

func (g *gateway) displayName(ctx context.Context, rid id.RoomID, uid id.UserID) string {
	if uid == g.cli.UserID {
		return "me"
	}
	if mem, err := g.cli.StateStore.GetMember(ctx, rid, uid); err == nil && mem != nil && mem.Displayname != "" {
		return mem.Displayname
	}
	return uid.Localpart()
}

// messages: oldest to newest, plus a token to page further back.
func (g *gateway) messages(ctx context.Context, rid id.RoomID, before string, limit int) ([]msg, string, error) {
	out := []msg{}
	next := before
	// keep paging until there are enough messages (state events and reactions do not count)
	for tries := 0; tries < 5 && len(out) < limit; tries++ {
		resp, err := g.cli.Messages(ctx, rid, next, "", mautrix.DirectionBackward, nil, limit*2)
		if err != nil {
			return nil, "", err
		}
		for _, ev := range resp.Chunk {
			if m, ok := g.render(ctx, ev); ok {
				out = append(out, m)
			}
		}
		next = resp.End
		if resp.End == "" || len(resp.Chunk) == 0 {
			next = ""
			break
		}
	}
	if len(out) > limit {
		out = out[:limit]
	}
	// oldest to newest
	for i, j := 0, len(out)-1; i < j; i, j = i+1, j-1 {
		out[i], out[j] = out[j], out[i]
	}
	return out, next, nil
}

// mediaOf fetches an attachment and decrypts it if needed. Returns bytes and mime type.
func (g *gateway) mediaOf(ctx context.Context, rid id.RoomID, eid id.EventID) ([]byte, string, error) {
	ev, err := g.cli.GetEvent(ctx, rid, eid)
	if err != nil {
		return nil, "", err
	}
	ev.RoomID = rid
	if ev.Type == event.EventEncrypted {
		_ = ev.Content.ParseRaw(ev.Type)
		if ev, err = g.crypto.Decrypt(ctx, ev); err != nil {
			return nil, "", err
		}
	}
	_ = ev.Content.ParseRaw(event.EventMessage)
	c := ev.Content.AsMessage()
	if c == nil {
		return nil, "", fmt.Errorf("not a message")
	}
	mime := "application/octet-stream"
	if c.Info != nil && c.Info.MimeType != "" {
		mime = c.Info.MimeType
	}
	if c.File != nil {
		uri, err := c.File.URL.Parse()
		if err != nil {
			return nil, "", err
		}
		data, err := g.cli.DownloadBytes(ctx, uri)
		if err != nil {
			return nil, "", err
		}
		data, err = c.File.DecryptInPlaceReturn(data)
		return data, mime, err
	}
	uri, err := c.URL.Parse()
	if err != nil {
		return nil, "", err
	}
	data, err := g.cli.DownloadBytes(ctx, uri)
	return data, mime, err
}

func jsonRaw(v any) json.RawMessage { b, _ := json.Marshal(v); return b }
