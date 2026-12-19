package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/crypto/attachment"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"
)

const maxUpload = 8 << 20 // voice messages from the MP02 are small; 8 MB is plenty

func serve(c config) error {
	g, err := newGateway(c)
	if err != nil {
		return err
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := g.start(ctx); err != nil {
		return err
	}
	srv := &http.Server{Addr: c.Listen, Handler: g.routes(), ReadHeaderTimeout: 10 * time.Second}
	go func() {
		<-ctx.Done()
		sctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(sctx)
	}()
	g.log.Info().Str("address", c.Listen).Stringer("session", g.cli.DeviceID).Msg("gateway listening")
	err = srv.ListenAndServe()
	_ = g.crypto.Close()
	if err == http.ErrServerClosed {
		return nil
	}
	return err
}

func (g *gateway) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /v1/health", func(w http.ResponseWriter, r *http.Request) { writeJSON(w, 200, map[string]any{"ok": true}) })
	mux.HandleFunc("GET /v1/rooms", g.auth(g.hRooms))
	mux.HandleFunc("GET /v1/rooms/{room}/messages", g.auth(g.hMessages))
	mux.HandleFunc("POST /v1/rooms/{room}/send", g.auth(g.hSend))
	mux.HandleFunc("POST /v1/rooms/{room}/voice", g.auth(g.hVoice))
	mux.HandleFunc("POST /v1/transcribe", g.auth(g.hTranscribe))
	mux.HandleFunc("POST /v1/rooms/{room}/read", g.auth(g.hRead))
	mux.HandleFunc("GET /v1/media/{room}/{event}", g.auth(g.hMedia))
	mux.HandleFunc("GET /v1/wait", g.auth(g.hWait))
	return mux
}

// --- access: bearer token + a simple per-IP limit on failed attempts

var (
	failMu sync.Mutex
	fails  = map[string][]time.Time{}
)

// clientIP: the connection address, or (only if MP02GW_IP_HEADER is set, because a client could forge it otherwise)
// the header your reverse proxy sets, e.g. CF-Connecting-IP or X-Real-IP.
func clientIP(c config, r *http.Request) string {
	if c.IPHeader != "" {
		if ip := strings.TrimSpace(r.Header.Get(c.IPHeader)); ip != "" {
			return ip
		}
	}
	if i := strings.LastIndex(r.RemoteAddr, ":"); i > 0 {
		return r.RemoteAddr[:i]
	}
	return r.RemoteAddr
}

func (g *gateway) auth(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		ip := clientIP(g.cfg, r)
		failMu.Lock()
		recent := fails[ip][:0]
		for _, t := range fails[ip] {
			if time.Since(t) < 10*time.Minute {
				recent = append(recent, t)
			}
		}
		fails[ip] = recent
		blocked := len(recent) >= 10
		failMu.Unlock()
		if blocked {
			writeErr(w, 429, "too many failed attempts")
			return
		}
		tok := strings.TrimPrefix(r.Header.Get("Authorization"), "Bearer ")
		if !tokenOK(g.cfg, tok) {
			failMu.Lock()
			fails[ip] = append(fails[ip], time.Now())
			failMu.Unlock()
			g.log.Warn().Str("ip", ip).Str("path", r.URL.Path).Msg("rejected: invalid token")
			writeErr(w, 401, "no access")
			return
		}
		if rs := r.PathValue("room"); rs != "" && !g.allowed(id.RoomID(rs)) {
			writeErr(w, 404, "unknown chat")
			return
		}
		h(w, r)
	}
}

// --- handlers

func (g *gateway) hRooms(w http.ResponseWriter, r *http.Request) {
	g.mu.Lock()
	v := g.version
	g.mu.Unlock()
	writeJSON(w, 200, map[string]any{"version": v, "rooms": g.list()})
}

func (g *gateway) hMessages(w http.ResponseWriter, r *http.Request) {
	limit, _ := strconv.Atoi(r.URL.Query().Get("limit"))
	if limit <= 0 || limit > 50 {
		limit = 20
	}
	msgs, next, err := g.messages(r.Context(), id.RoomID(r.PathValue("room")), r.URL.Query().Get("before"), limit)
	if err != nil {
		g.log.Warn().Err(err).Msg("fetching messages failed")
		writeErr(w, 502, "homeserver unreachable")
		return
	}
	writeJSON(w, 200, map[string]any{"messages": msgs, "before": next})
}

func (g *gateway) hSend(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Body string `json:"body"`
		Txn  string `json:"txn"` // chosen by the phone, so a retry does not send twice
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&req); err != nil || strings.TrimSpace(req.Body) == "" {
		writeErr(w, 400, "empty or invalid text")
		return
	}
	content := &event.MessageEventContent{MsgType: event.MsgText, Body: req.Body}
	var extra []mautrix.ReqSendEvent
	if req.Txn != "" {
		extra = append(extra, mautrix.ReqSendEvent{TransactionID: "mp02-" + req.Txn})
	}
	resp, err := g.cli.SendMessageEvent(r.Context(), id.RoomID(r.PathValue("room")), event.EventMessage, content, extra...)
	if err != nil {
		g.log.Warn().Err(err).Msg("sending failed")
		writeErr(w, 502, "sending failed")
		return
	}
	writeJSON(w, 200, map[string]any{"id": resp.EventID})
}

// hVoice: raw audio in the body (Content-Type from the phone, e.g. audio/mp4), ?ms=duration.
func (g *gateway) hVoice(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	rid := id.RoomID(r.PathValue("room"))
	data, err := io.ReadAll(io.LimitReader(r.Body, maxUpload+1))
	if err != nil || len(data) == 0 || len(data) > maxUpload {
		writeErr(w, 400, "no or too large recording")
		return
	}
	mime := r.Header.Get("Content-Type")
	if mime == "" || !strings.HasPrefix(mime, "audio/") {
		mime = "audio/mp4"
	}
	ms, _ := strconv.Atoi(r.URL.Query().Get("ms"))
	content := &event.MessageEventContent{
		MsgType:      event.MsgAudio,
		Body:         "Voice message" + voiceExt(mime),
		Info:         &event.FileInfo{MimeType: mime, Size: len(data), Duration: ms},
		MSC3245Voice: &event.MSC3245Voice{},
		MSC1767Audio: &event.MSC1767Audio{Duration: ms},
	}
	encrypted, _ := g.cli.StateStore.IsEncrypted(ctx, rid)
	upMime := mime
	if encrypted {
		ef := attachment.NewEncryptedFile()
		ef.EncryptInPlace(data)
		upMime = "application/octet-stream"
		up, err := g.cli.UploadBytes(ctx, data, upMime)
		if err != nil {
			writeErr(w, 502, "upload failed")
			return
		}
		content.File = &event.EncryptedFileInfo{EncryptedFile: *ef, URL: up.ContentURI.CUString()}
	} else {
		up, err := g.cli.UploadBytes(ctx, data, upMime)
		if err != nil {
			writeErr(w, 502, "upload failed")
			return
		}
		content.URL = up.ContentURI.CUString()
	}
	// the empty voice marker gets lost when marshalling the struct, so set it in Raw
	full := &event.Content{Parsed: content, Raw: map[string]any{"org.matrix.msc3245.voice": map[string]any{}}}
	resp, err := g.cli.SendMessageEvent(ctx, rid, event.EventMessage, full)
	if err != nil {
		writeErr(w, 502, "sending failed")
		return
	}
	writeJSON(w, 200, map[string]any{"id": resp.EventID})
}

func (g *gateway) hRead(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Event id.EventID `json:"event"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 4<<10)).Decode(&req); err != nil || req.Event == "" {
		writeErr(w, 400, "event missing")
		return
	}
	rid := id.RoomID(r.PathValue("room"))
	if err := g.cli.MarkRead(r.Context(), rid, req.Event); err != nil {
		writeErr(w, 502, "marking as read failed")
		return
	}
	g.mu.Lock()
	if g.unread[rid] != 0 {
		g.unread[rid] = 0
		g.bump()
	}
	g.mu.Unlock()
	writeJSON(w, 200, map[string]any{"ok": true})
}

func (g *gateway) hMedia(w http.ResponseWriter, r *http.Request) {
	data, mime, err := g.mediaOf(r.Context(), id.RoomID(r.PathValue("room")), id.EventID(r.PathValue("event")))
	if err != nil {
		g.log.Warn().Err(err).Msg("attachment failed")
		writeErr(w, 502, "attachment not available")
		return
	}
	w.Header().Set("Content-Type", mime)
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	_, _ = w.Write(data)
}

// hWait waits up to ?s= seconds (default 50, max 60; Cloudflare cuts requests after 100 s)
// until the version is greater than ?since=.
func (g *gateway) hWait(w http.ResponseWriter, r *http.Request) {
	since, _ := strconv.ParseInt(r.URL.Query().Get("since"), 10, 64)
	secs, _ := strconv.Atoi(r.URL.Query().Get("s"))
	if secs <= 0 || secs > 60 {
		secs = 50
	}
	deadline := time.After(time.Duration(secs) * time.Second)
	for {
		g.mu.Lock()
		v, ch := g.version, g.changed
		g.mu.Unlock()
		if v > since {
			writeJSON(w, 200, map[string]any{"version": v, "changed": true})
			return
		}
		select {
		case <-ch:
		case <-deadline:
			writeJSON(w, 200, map[string]any{"version": v, "changed": false})
			return
		case <-r.Context().Done():
			return
		}
	}
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func writeErr(w http.ResponseWriter, code int, msg string) {
	writeJSON(w, code, map[string]any{"error": msg})
}

// voiceExt: file name extension for the recording's mime type (bridges look at both).
func voiceExt(mime string) string {
	switch strings.SplitN(mime, ";", 2)[0] {
	case "audio/aac":
		return ".aac"
	case "audio/ogg":
		return ".ogg"
	case "audio/mpeg":
		return ".mp3"
	}
	return ".m4a"
}
