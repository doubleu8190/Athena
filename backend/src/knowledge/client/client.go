package embedding

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"strings"
	"time"
)

const maxEmbeddingRetries = 2

// Config 远程 OpenAI 兼容 Embedding 配置。
type Config struct {
	BaseURL        string
	APIKey         string
	Model          string
	Dimensions     int
	SendDimensions bool
	TimeoutSeconds float64
	BatchSize      int
}

// Client 远程 OpenAI 兼容 Embedding 客户端。
type Client struct {
	cfg        Config
	httpClient *http.Client
	endpoint   string
}

// NewClient 校验配置并创建远程 Embedding 客户端。
func NewClient(cfg Config) (*Client, error) {
	return NewClientWithHTTP(cfg, nil)
}

// NewClientWithHTTP 允许注入自定义 *http.Client（便于单测或自定义传输）。
func NewClientWithHTTP(cfg Config, httpClient *http.Client) (*Client, error) {
	base := strings.TrimRight(strings.TrimSpace(cfg.BaseURL), "/")
	u, err := url.Parse(base)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil, errors.New("embedding_config_invalid")
	}
	if strings.TrimSpace(cfg.Model) == "" || cfg.Dimensions < 1 {
		return nil, errors.New("embedding_config_invalid")
	}
	if cfg.BatchSize < 1 {
		cfg.BatchSize = 32
	}
	if cfg.TimeoutSeconds <= 0 {
		cfg.TimeoutSeconds = 30
	}
	if httpClient == nil {
		httpClient = &http.Client{
			Timeout: time.Duration(cfg.TimeoutSeconds * float64(time.Second)),
		}
	}
	return &Client{
		cfg:        cfg,
		httpClient: httpClient,
		endpoint:   base + "/embeddings",
	}, nil
}

// EmbedTexts 批量将文本转换为固定维度的浮点向量切片。
func (c *Client) EmbedTexts(ctx context.Context, texts []string) ([][]float32, error) {
	if len(texts) == 0 {
		return nil, nil
	}
	out := make([][]float32, 0, len(texts))
	for start := 0; start < len(texts); start += c.cfg.BatchSize {
		end := start + c.cfg.BatchSize
		if end > len(texts) {
			end = len(texts)
		}
		batchVecs, err := c.embedBatchWithRetry(ctx, texts[start:end])
		if err != nil {
			return nil, err
		}
		out = append(out, batchVecs...)
	}
	return out, nil
}

func (c *Client) embedBatchWithRetry(ctx context.Context, batch []string) ([][]float32, error) {
	var lastErr error
	for attempt := 0; attempt <= maxEmbeddingRetries; attempt++ {
		if attempt > 0 {
			backoff := time.Duration(attempt) * 300 * time.Millisecond
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(backoff):
			}
		}
		vecs, retryable, err := c.embedBatchOnce(ctx, batch)
		if err == nil {
			return vecs, nil
		}
		lastErr = err
		if !retryable {
			return nil, err
		}
	}
	return nil, lastErr
}

func (c *Client) embedBatchOnce(ctx context.Context, batch []string) ([][]float32, bool, error) {
	payload := map[string]any{
		"model": c.cfg.Model,
		"input": batch,
	}
	if c.cfg.SendDimensions {
		payload["dimensions"] = c.cfg.Dimensions
	}
	bodyBytes, err := json.Marshal(payload)
	if err != nil {
		return nil, false, err
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(bodyBytes))
	if err != nil {
		return nil, false, err
	}
	req.Header.Set("Content-Type", "application/json")
	if c.cfg.APIKey != "" {
		req.Header.Set("Authorization", "Bearer "+c.cfg.APIKey)
	}

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, true, fmt.Errorf("embedding_upstream_error: %w", err)
	}
	defer resp.Body.Close()

	if resp.StatusCode == http.StatusTooManyRequests || resp.StatusCode >= 500 {
		return nil, true, fmt.Errorf("embedding_upstream_error: status=%d", resp.StatusCode)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, false, fmt.Errorf("embedding_upstream_error: status=%d", resp.StatusCode)
	}

	raw, err := io.ReadAll(io.LimitReader(resp.Body, 16*1024*1024))
	if err != nil {
		return nil, true, fmt.Errorf("embedding_upstream_error: %w", err)
	}

	var parsed struct {
		Data []struct {
			Index     int       `json:"index"`
			Embedding []float64 `json:"embedding"`
		} `json:"data"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil, false, errors.New("embedding_response_invalid")
	}
	if len(parsed.Data) != len(batch) {
		return nil, false, errors.New("embedding_response_invalid")
	}

	out := make([][]float32, len(batch))
	for _, item := range parsed.Data {
		if item.Index < 0 || item.Index >= len(batch) || len(item.Embedding) != c.cfg.Dimensions {
			return nil, false, errors.New("embedding_response_invalid")
		}
		vec := make([]float32, len(item.Embedding))
		for j, v := range item.Embedding {
			if math.IsNaN(v) || math.IsInf(v, 0) {
				return nil, false, errors.New("embedding_response_invalid")
			}
			vec[j] = float32(v)
		}
		out[item.Index] = vec
	}
	for _, v := range out {
		if v == nil {
			return nil, false, errors.New("embedding_response_invalid")
		}
	}
	return out, false, nil
}
