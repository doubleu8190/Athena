package knowledge

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"sort"
	"strings"
	"time"

	"athena-golang/src/config"
)

type rerankClient struct {
	cfg  config.RerankSettings
	http *http.Client
}

func (s *KnowledgeService) ConfigureRerank(cfg config.RerankSettings) {
	if cfg.BaseURL == "" {
		return
	}
	s.rerank = &rerankClient{
		cfg: cfg,
		http: &http.Client{
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
	}
}

func (c *rerankClient) rank(ctx context.Context, query string, hits []KnowledgeSearchHit) ([]KnowledgeSearchHit, error) {
	docs := make([]string, len(hits))
	for i, h := range hits {
		docs[i] = h.Content
	}
	payload := map[string]any{"query": query, "documents": docs, "top_n": len(docs), "return_documents": false}
	if c.cfg.Model != "" {
		payload["model"] = c.cfg.Model
	}
	request, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	endpoint := strings.TrimRight(c.cfg.BaseURL, "/")
	if !strings.HasSuffix(strings.ToLower(endpoint), "/rerank") {
		endpoint += "/rerank"
	}

	ctx, cancel := context.WithTimeout(ctx, time.Duration(c.cfg.TimeoutSeconds*float64(time.Second)))
	defer cancel()
	for attempt := 0; ; attempt++ {
		raw, retryable, err := c.call(ctx, endpoint, request)
		if err == nil {
			return decodeRerank(raw, hits, c.cfg.MinScore)
		}
		if !retryable || attempt >= c.cfg.MaxRetries {
			return nil, err
		}
		timer := time.NewTimer(200 * time.Millisecond)
		select {
		case <-ctx.Done():
			timer.Stop()
			return nil, ctx.Err()
		case <-timer.C:
		}
	}
}

func (c *rerankClient) call(ctx context.Context, endpoint string, data []byte) ([]byte, bool, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(data))
	if err != nil {
		return nil, false, errors.New("rerank_base_url_invalid")
	}
	req.Header.Set("Content-Type", "application/json")
	if c.cfg.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+c.cfg.APIKey)
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return nil, true, errors.New("rerank_upstream_unavailable")
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, resp.StatusCode == 429 || resp.StatusCode >= 500, errors.New("rerank_upstream_error")
	}
	const maxResponseSize = 1 << 20
	response, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseSize+1))
	if err != nil {
		return nil, true, errors.New("rerank_upstream_unavailable")
	}
	if len(response) > maxResponseSize {
		return nil, false, errors.New("rerank_response_invalid")
	}
	return response, false, nil
}

func decodeRerank(raw []byte, hits []KnowledgeSearchHit, minScore float64) ([]KnowledgeSearchHit, error) {
	type item struct {
		Index     *int     `json:"index"`
		Relevance *float64 `json:"relevance_score"`
		Score     *float64 `json:"score"`
	}
	var entries []item
	if raw = bytes.TrimSpace(raw); bytes.HasPrefix(raw, []byte("[")) {
		if err := json.Unmarshal(raw, &entries); err != nil {
			return nil, errors.New("rerank_response_invalid")
		}
	} else {
		var response struct {
			Results []item `json:"results"`
		}
		if err := json.Unmarshal(raw, &response); err != nil || response.Results == nil {
			return nil, errors.New("rerank_response_invalid")
		}
		entries = response.Results
	}
	seen := make([]bool, len(hits))
	for i := range entries {
		entry := &entries[i]
		if entry.Index == nil || *entry.Index < 0 || *entry.Index >= len(hits) || seen[*entry.Index] {
			return nil, errors.New("rerank_index_invalid")
		}
		seen[*entry.Index] = true
		if entry.Relevance == nil {
			entry.Relevance = entry.Score
		}
		if entry.Relevance == nil {
			return nil, errors.New("rerank_score_invalid")
		}
	}
	sort.Slice(entries, func(i, j int) bool {
		if *entries[i].Relevance == *entries[j].Relevance {
			return *entries[i].Index < *entries[j].Index
		}
		return *entries[i].Relevance > *entries[j].Relevance
	})
	ranked := make([]KnowledgeSearchHit, 0, len(entries))
	for _, entry := range entries {
		if *entry.Relevance >= minScore {
			hit := hits[*entry.Index]
			hit.Score = *entry.Relevance
			ranked = append(ranked, hit)
		}
	}
	return ranked, nil
}
