package main

// Speech to text: the phone records a short clip, this server sends it to an OpenAI-compatible
// transcription service (e.g. a local faster-whisper container). The recording is not kept.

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

var sttHTTP = &http.Client{Timeout: 120 * time.Second}

func (s *server) transcribe(ctx context.Context, audio []byte, mime string) (string, error) {
	if s.cfg.STTURL == "" {
		return "", fmt.Errorf("dictation not configured")
	}
	var body bytes.Buffer
	mw := multipart.NewWriter(&body)
	ext := ".m4a"
	if strings.Contains(mime, "aac") {
		ext = ".aac"
	}
	fw, err := mw.CreateFormFile("file", "audio"+ext)
	if err != nil {
		return "", err
	}
	if _, err := fw.Write(audio); err != nil {
		return "", err
	}
	if s.cfg.STTModel != "" {
		_ = mw.WriteField("model", s.cfg.STTModel)
	}
	_ = mw.WriteField("language", "nl")
	if s.cfg.STTLocal {
		_ = mw.WriteField("vad_filter", "true") // faster-whisper only: strip silence
	}
	_ = mw.WriteField("response_format", "json")
	if err := mw.Close(); err != nil {
		return "", err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, strings.TrimRight(s.cfg.STTURL, "/")+"/v1/audio/transcriptions", &body)
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", mw.FormDataContentType())
	if s.cfg.STTKey != "" {
		req.Header.Set("Authorization", "Bearer "+s.cfg.STTKey)
	}
	resp, err := sttHTTP.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("transcription: HTTP %d", resp.StatusCode)
	}
	var out struct {
		Text string `json:"text"`
	}
	if err := json.Unmarshal(data, &out); err != nil {
		return "", err
	}
	return strings.TrimSpace(out.Text), nil
}
