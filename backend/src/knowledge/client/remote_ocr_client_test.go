package client

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"athena-golang/src/config"
)

func TestRemoteOCRClient_BatchingAndAuth(t *testing.T) {
	var seenPages []string
	var seenAuth []string

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/ocr/recognize" {
			http.NotFound(w, r)
			return
		}
		seenAuth = append(seenAuth, r.Header.Get("Authorization"))
		if err := r.ParseMultipartForm(4 << 20); err != nil {
			t.Fatalf("parse multipart failed: %v", err)
		}
		pagesParam := r.FormValue("pages")
		seenPages = append(seenPages, pagesParam)

		w.Header().Set("Content-Type", "application/json")
		resp := ocrRecognizeResponse{Text: "batch"}
		for _, tok := range strings.Split(pagesParam, ",") {
			if tok == "" {
				continue
			}
			var p int
			switch tok {
			case "1":
				p = 1
			case "2":
				p = 2
			case "3":
				p = 3
			}
			resp.Pages = append(resp.Pages, struct {
				Page int    `json:"page"`
				Text string `json:"text"`
			}{Page: p, Text: "OCR 第 " + tok + " 页"})
		}
		_ = json.NewEncoder(w).Encode(resp)
	}))
	defer srv.Close()

	c := NewRemoteOCRClient(config.OCRProperties{
		BaseURL:          srv.URL,
		APIKey:           "go-ocr-key",
		TimeoutSeconds:   10,
		MaxPagesPerBatch: 2,
		MinTextChars:     20,
	})

	out, err := c.ExtractPDFPages(context.Background(), "scan.pdf", []byte("%PDF-1.4..."), []int{1, 2, 3})
	if err != nil {
		t.Fatalf("ExtractPDFPages failed: %v", err)
	}
	if len(seenPages) != 2 || seenPages[0] != "1,2" || seenPages[1] != "3" {
		t.Fatalf("unexpected batch pages: %+v", seenPages)
	}
	for _, auth := range seenAuth {
		if auth != "Bearer go-ocr-key" {
			t.Fatalf("unexpected auth header: %q", auth)
		}
	}
	if out[1] != "OCR 第 1 页" || out[3] != "OCR 第 3 页" {
		t.Fatalf("unexpected ocr results: %+v", out)
	}
}

func TestRemoteOCRClient_UnconfiguredAndUpstreamError(t *testing.T) {
	unconfigured := NewRemoteOCRClient(config.OCRProperties{})
	if unconfigured.IsConfigured() {
		t.Fatal("expected IsConfigured() == false")
	}
	if _, err := unconfigured.ExtractText(context.Background(), "a.png", []byte("png")); err == nil {
		t.Fatal("expected error when OCR is unconfigured")
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer srv.Close()

	client := NewRemoteOCRClient(config.OCRProperties{BaseURL: srv.URL, TimeoutSeconds: 5})
	if _, err := client.ExtractText(context.Background(), "a.png", []byte("png")); err == nil {
		t.Fatal("expected upstream error")
	}
}
