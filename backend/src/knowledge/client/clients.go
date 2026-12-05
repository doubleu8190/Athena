package client

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"athena-golang/src/config"
)

// RemoteEmbeddingClient 对应 RemoteEmbeddingClient.java，调用 OpenAI 兼容 /embeddings 端点。
type RemoteEmbeddingClient struct {
	props      config.EmbeddingProperties
	httpClient *http.Client
}

func NewRemoteEmbeddingClient(props config.EmbeddingProperties) *RemoteEmbeddingClient {
	if strings.TrimSpace(props.BaseURL) == "" {
		return nil
	}
	timeout := time.Duration(max(1.0, props.TimeoutSeconds)) * time.Second
	return &RemoteEmbeddingClient{
		props:      props,
		httpClient: config.NewDefaultHTTPClient(timeout),
	}
}

func (c *RemoteEmbeddingClient) ProfileID() string {
	if c == nil || strings.TrimSpace(c.props.Model) == "" {
		return ""
	}
	return fmt.Sprintf("remote:%s:%d", strings.TrimSpace(c.props.Model), c.props.Dimensions)
}

func (c *RemoteEmbeddingClient) EmbedBatch(ctx context.Context, texts []string) ([][]float32, error) {
	if c == nil || len(texts) == 0 {
		return nil, nil
	}
	batchSize := c.props.BatchSize
	if batchSize <= 0 {
		batchSize = 32
	}
	all := make([][]float32, 0, len(texts))
	for start := 0; start < len(texts); start += batchSize {
		end := min(len(texts), start+batchSize)
		part, err := c.embedChunk(ctx, texts[start:end])
		if err != nil {
			return nil, err
		}
		all = append(all, part...)
	}
	return all, nil
}

func (c *RemoteEmbeddingClient) embedChunk(ctx context.Context, inputs []string) ([][]float32, error) {
	payload := map[string]any{
		"model": c.props.Model,
		"input": inputs,
	}
	if c.props.SendDimensions && c.props.Dimensions > 0 {
		payload["dimensions"] = c.props.Dimensions
	}
	rawBody, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	endpoint := strings.TrimRight(strings.TrimSpace(c.props.BaseURL), "/") + "/embeddings"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(rawBody))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if c.props.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+c.props.APIKey)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("embedding http status=%d", resp.StatusCode)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 32*1024*1024))
	if err != nil {
		return nil, err
	}
	var parsed struct {
		Data []struct {
			Index     int       `json:"index"`
			Embedding []float32 `json:"embedding"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil, err
	}
	if len(parsed.Data) != len(inputs) {
		return nil, fmt.Errorf("embedding_count_mismatch")
	}
	out := make([][]float32, len(inputs))
	for _, item := range parsed.Data {
		if item.Index < 0 || item.Index >= len(out) || out[item.Index] != nil {
			return nil, fmt.Errorf("embedding_index_invalid")
		}
		if len(item.Embedding) == 0 || (c.props.Dimensions > 0 && len(item.Embedding) != c.props.Dimensions) {
			return nil, fmt.Errorf("embedding_dimensions_invalid")
		}
		out[item.Index] = item.Embedding
	}
	return out, nil
}

// RemoteRerankClient 对应 RemoteRerankClient.java，调用可选远程重排服务。
type RemoteRerankClient struct {
	props      config.RerankProperties
	httpClient *http.Client
}

func NewRemoteRerankClient(props config.RerankProperties) *RemoteRerankClient {
	if strings.TrimSpace(props.BaseURL) == "" {
		return nil
	}
	timeout := time.Duration(max(1.0, props.TimeoutSeconds)) * time.Second
	return &RemoteRerankClient{
		props:      props,
		httpClient: config.NewDefaultHTTPClient(timeout),
	}
}

type RerankResultItem struct {
	Index          int     `json:"index"`
	RelevanceScore float64 `json:"relevance_score"`
}

func (c *RemoteRerankClient) Rerank(ctx context.Context, query string, documents []string, topN int) ([]RerankResultItem, error) {
	if c == nil || len(documents) == 0 {
		return nil, nil
	}
	payload := map[string]any{
		"model":     c.props.Model,
		"query":     query,
		"documents": documents,
		"top_n":     topN,
	}
	rawBody, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	endpoint := strings.TrimRight(strings.TrimSpace(c.props.BaseURL), "/") + "/rerank"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(rawBody))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if c.props.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+c.props.APIKey)
	}
	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("rerank http status=%d", resp.StatusCode)
	}
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 8*1024*1024))
	if err != nil {
		return nil, err
	}
	var parsed struct {
		Results []RerankResultItem `json:"results"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil, err
	}
	return parsed.Results, nil
}
