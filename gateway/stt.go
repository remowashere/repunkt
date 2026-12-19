package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"strings"
	"time"
)

// Dictation: the phone records a short clip and the gateway turns it into text,
// which the phone shows for review before sending as an ordinary message. The
// recording is never put into the room.
//
// The backend is any OpenAI-compatible transcription server. Locally that is a
// faster-whisper container on the comms network (MP02GW_STT_URL=http://mp02-stt:8000);
// pointing the three MP02GW_STT_* variables at an online model instead needs no
// change on the phone.

var sttHTTP = &http.Client{Timeout: 120 * time.Second}

// transcribe sends the recording to the STT backend and returns the recognised text.
func (g *gateway) transcribe(ctx context.Context, audio []byte, mime string) (string, error) {
	if g.cfg.STTURL == "" {
		return "", fmt.Errorf("transcription not configured")
	}

	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	fw, err := mw.CreateFormFile("file", "audio"+voiceExt(mime))
	if err != nil {
		return "", err
	}
	if _, err := fw.Write(audio); err != nil {
		return "", err
	}
	if g.cfg.STTModel != "" {
		_ = mw.WriteField("model", g.cfg.STTModel)
	}
	if g.cfg.STTLang != "" {
		_ = mw.WriteField("language", g.cfg.STTLang)
	}
	// Only sent when configured, so online backends (e.g. OpenAI) are not given
	// faster-whisper-only fields they would reject.
	if g.cfg.STTHotwords != "" {
		_ = mw.WriteField("hotwords", g.cfg.STTHotwords)
	}
	if v := strings.ToLower(g.cfg.STTVad); v == "1" || v == "true" || v == "yes" {
		_ = mw.WriteField("vad_filter", "true")
	}
	_ = mw.WriteField("response_format", "json")
	if err := mw.Close(); err != nil {
		return "", err
	}

	url := strings.TrimRight(g.cfg.STTURL, "/") + "/v1/audio/transcriptions"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, url, &body)
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", mw.FormDataContentType())
	if g.cfg.STTKey != "" {
		req.Header.Set("Authorization", "Bearer "+g.cfg.STTKey)
	}

	resp, err := sttHTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	rb, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("stt backend: HTTP %d", resp.StatusCode)
	}
	var out struct {
		Text string `json:"text"`
	}
	if err := json.Unmarshal(rb, &out); err != nil {
		return "", fmt.Errorf("stt backend: bad response: %w", err)
	}
	return strings.TrimSpace(out.Text), nil
}

// hTranscribe: raw audio in the body (Content-Type from the phone), returns {"text": …}.
func (g *gateway) hTranscribe(w http.ResponseWriter, r *http.Request) {
	if g.cfg.STTURL == "" {
		writeErr(w, 503, "dictation not available")
		return
	}
	data, err := io.ReadAll(io.LimitReader(r.Body, maxUpload+1))
	if err != nil || len(data) == 0 || len(data) > maxUpload {
		writeErr(w, 400, "no or too large recording")
		return
	}
	mime := r.Header.Get("Content-Type")
	if mime == "" || !strings.HasPrefix(mime, "audio/") {
		mime = "audio/mp4"
	}
	text, err := g.transcribe(r.Context(), data, mime)
	if err != nil {
		g.log.Warn().Err(err).Msg("transcription failed")
		writeErr(w, 502, "transcription failed")
		return
	}
	writeJSON(w, 200, map[string]any{"text": text})
}
