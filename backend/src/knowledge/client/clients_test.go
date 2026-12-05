package client

import (
	"context"
	"io"
	"net/http"
	"strings"
	"testing"

	"athena-golang/src/config"
)

type rtFunc func(*http.Request) (*http.Response, error)

func (f rtFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestRemoteEmbeddingClient(t *testing.T) {
	if NewRemoteEmbeddingClient(config.EmbeddingProperties{}) != nil {
		t.Fatal("expected nil when BaseURL empty")
	}
	var nilClient *RemoteEmbeddingClient
	if nilClient.ProfileID() != "" {
		t.Fatal("expected empty ProfileID")
	}
	if res, err := nilClient.EmbedBatch(context.Background(), []string{"a"}); err != nil || res != nil {
		t.Fatal("nil client should return nil")
	}

	c := NewRemoteEmbeddingClient(config.EmbeddingProperties{
		BaseURL:        "https://embed.example/v1",
		APIKey:         "key1",
		Model:          "bge-m3",
		Dimensions:     2,
		SendDimensions: true,
		BatchSize:      1,
		TimeoutSeconds: 5,
	})
	if c.ProfileID() != "remote:bge-m3:2" {
		t.Fatalf("unexpected ProfileID: %q", c.ProfileID())
	}

	// Success with batching
	c.httpClient = &http.Client{Transport: rtFunc(func(r *http.Request) (*http.Response, error) {
		if r.Header.Get("Authorization") != "Bearer key1" {
			t.Fatalf("missing auth header")
		}
		return &http.Response{
			StatusCode: 200,
			Body:       io.NopCloser(strings.NewReader(`{"data":[{"index":0,"embedding":[0.1,0.2]}]}`)),
		}, nil
	})}
	vecs, err := c.EmbedBatch(context.Background(), []string{"a", "b"})
	if err != nil || len(vecs) != 2 || len(vecs[0]) != 2 {
		t.Fatalf("EmbedBatch failed: %+v %v", vecs, err)
	}

	// Non-2xx status
	c.httpClient = &http.Client{Transport: rtFunc(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 500, Body: io.NopCloser(strings.NewReader("err"))}, nil
	})}
	if _, err := c.EmbedBatch(context.Background(), []string{"a"}); err == nil {
		t.Fatal("expected http status error")
	}

	// Count mismatch
	c.httpClient = &http.Client{Transport: rtFunc(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"data":[]}`))}, nil
	})}
	if _, err := c.EmbedBatch(context.Background(), []string{"a"}); err == nil {
		t.Fatal("expected count mismatch")
	}

	// Invalid index
	c.httpClient = &http.Client{Transport: rtFunc(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"data":[{"index":5,"embedding":[0.1,0.2]}]}`))}, nil
	})}
	if _, err := c.EmbedBatch(context.Background(), []string{"a"}); err == nil {
		t.Fatal("expected index invalid")
	}

	// Dimension mismatch
	c.httpClient = &http.Client{Transport: rtFunc(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 200, Body: io.NopCloser(strings.NewReader(`{"data":[{"index":0,"embedding":[0.1]}]}`))}, nil
	})}
	if _, err := c.EmbedBatch(context.Background(), []string{"a"}); err == nil {
		t.Fatal("expected dimension error")
	}
}

func TestRemoteRerankClient(t *testing.T) {
	if NewRemoteRerankClient(config.RerankProperties{}) != nil {
		t.Fatal("expected nil when BaseURL empty")
	}
	var nilClient *RemoteRerankClient
	if res, err := nilClient.Rerank(context.Background(), "q", []string{"a"}, 1); err != nil || res != nil {
		t.Fatal("nil client should return nil")
	}

	c := NewRemoteRerankClient(config.RerankProperties{
		BaseURL:        "https://rerank.example/v1",
		APIKey:         "key2",
		Model:          "bge-reranker",
		TimeoutSeconds: 5,
	})
	c.httpClient = &http.Client{Transport: rtFunc(func(r *http.Request) (*http.Response, error) {
		if r.Header.Get("Authorization") != "Bearer key2" {
			t.Fatalf("missing auth header")
		}
		return &http.Response{
			StatusCode: 200,
			Body:       io.NopCloser(strings.NewReader(`{"results":[{"index":1,"relevance_score":0.95}]}`)),
		}, nil
	})}
	items, err := c.Rerank(context.Background(), "q", []string{"d1", "d2"}, 1)
	if err != nil || len(items) != 1 || items[0].Index != 1 {
		t.Fatalf("Rerank failed: %+v %v", items, err)
	}

	c.httpClient = &http.Client{Transport: rtFunc(func(*http.Request) (*http.Response, error) {
		return &http.Response{StatusCode: 503, Body: io.NopCloser(strings.NewReader("down"))}, nil
	})}
	if _, err := c.Rerank(context.Background(), "q", []string{"d1"}, 1); err == nil {
		t.Fatal("expected rerank error")
	}
}
