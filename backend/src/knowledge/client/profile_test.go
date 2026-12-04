package embedding

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"
)

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) {
	return f(r)
}

func TestRemoteEmbeddingProfileID(t *testing.T) {
	id1, err := RemoteEmbeddingProfileID("BAAI/bge-m3", 1024)
	if err != nil || id1 != "openai_compatible:BAAI/bge-m3:1024" {
		t.Fatalf("unexpected profile id: %q err=%v", id1, err)
	}

	longModel := strings.Repeat("m", 130)
	id2, err := RemoteEmbeddingProfileID(longModel, 1024)
	if err != nil || len(id2) > MaxProfileIDLength || !strings.HasPrefix(id2, "openai_compatible:sha256:") {
		t.Fatalf("unexpected hashed profile id: %q err=%v", id2, err)
	}
}

func TestEmbeddingClientEmbedTexts(t *testing.T) {
	httpCli := &http.Client{
		Transport: roundTripFunc(func(r *http.Request) (*http.Response, error) {
			var req struct {
				Input []string `json:"input"`
			}
			_ = json.NewDecoder(r.Body).Decode(&req)
			data := make([]map[string]any, len(req.Input))
			for i := range req.Input {
				data[i] = map[string]any{
					"index":     i,
					"embedding": []float64{0.1, 0.2, 0.3, 0.4},
				}
			}
			b, _ := json.Marshal(map[string]any{"data": data})
			return &http.Response{
				StatusCode: http.StatusOK,
				Header:     make(http.Header),
				Body:       io.NopCloser(bytes.NewReader(b)),
			}, nil
		}),
	}

	cli, err := NewClientWithHTTP(Config{
		BaseURL:        "https://embedding.mock.local/v1",
		Model:          "test-emb",
		Dimensions:     4,
		SendDimensions: true,
		BatchSize:      2,
	}, httpCli)
	if err != nil {
		t.Fatal(err)
	}
	vecs, err := cli.EmbedTexts(context.Background(), []string{"文本1", "文本2", "文本3"})
	if err != nil {
		t.Fatalf("EmbedTexts failed: %v", err)
	}
	if len(vecs) != 3 || len(vecs[0]) != 4 {
		t.Fatalf("unexpected vectors: %+v", vecs)
	}
}
