package client

import (
	"context"
	"errors"
	"io"
	"net/http"
	"strings"
	"testing"

	"athena-golang/src/config"
)

type kbcFinalRT func(*http.Request) (*http.Response, error)

func (f kbcFinalRT) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestKnowledgeClientsFinalBranches(t *testing.T) {
	// Nil receivers & empty inputs
	var nilEmb *RemoteEmbeddingClient
	if nilEmb.ProfileID() != "" {
		t.Fatal("expected empty profile id")
	}
	if vecs, err := nilEmb.EmbedBatch(context.Background(), []string{"a"}); err != nil || vecs != nil {
		t.Fatal("expected nil on nil embed client")
	}
	var nilRR *RemoteRerankClient
	if res, err := nilRR.Rerank(context.Background(), "q", []string{"d"}, 1); err != nil || res != nil {
		t.Fatal("expected nil on nil rerank client")
	}
	if NewRemoteEmbeddingClient(config.EmbeddingProperties{}) != nil || NewRemoteRerankClient(config.RerankProperties{}) != nil {
		t.Fatal("expected nil when BaseURL empty")
	}

	// RemoteEmbeddingClient error cases: transport err, 500, bad JSON, count mismatch, invalid index, invalid dims, SendDimensions=true
	emb := NewRemoteEmbeddingClient(config.EmbeddingProperties{
		BaseURL: "https://embed.local/v1", Model: "m1", Dimensions: 2, SendDimensions: true, BatchSize: 1,
	})
	if emb.ProfileID() != "remote:m1:2" {
		t.Fatalf("unexpected ProfileID: %s", emb.ProfileID())
	}
	for _, tc := range []struct {
		err    error
		status int
		body   string
	}{
		{errors.New("net"), 0, ""},
		{nil, 500, "err"},
		{nil, 200, "bad-json"},
		{nil, 200, `{"data":[]}`},
		{nil, 200, `{"data":[{"index":9,"embedding":[1,2]}]}`},
		{nil, 200, `{"data":[{"index":0,"embedding":[1]}]}`},
	} {
		emb.httpClient = &http.Client{Transport: kbcFinalRT(func(*http.Request) (*http.Response, error) {
			if tc.err != nil {
				return nil, tc.err
			}
			return &http.Response{StatusCode: tc.status, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})}
		if _, err := emb.EmbedBatch(context.Background(), []string{"hello"}); err == nil {
			t.Fatalf("expected error for case %+v", tc)
		}
	}

	// RemoteRerankClient error cases: transport err, 500, bad JSON
	rr := NewRemoteRerankClient(config.RerankProperties{BaseURL: "https://rerank.local/v1", Model: "r1"})
	for _, tc := range []struct {
		err    error
		status int
		body   string
	}{
		{errors.New("net"), 0, ""},
		{nil, 500, "err"},
		{nil, 200, "bad-json"},
	} {
		rr.httpClient = &http.Client{Transport: kbcFinalRT(func(*http.Request) (*http.Response, error) {
			if tc.err != nil {
				return nil, tc.err
			}
			return &http.Response{StatusCode: tc.status, Header: http.Header{}, Body: io.NopCloser(strings.NewReader(tc.body))}, nil
		})}
		if _, err := rr.Rerank(context.Background(), "q", []string{"doc"}, 1); err == nil {
			t.Fatalf("expected rerank error for case %+v", tc)
		}
	}
}
