package client

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"strconv"
	"strings"
	"time"

	"athena-golang/src/config"
	"athena-golang/src/web"
)

// RemoteOCRClient 基于标准 net/http 对接独立 Athena_OCR 服务，支持单文件与 PDF 按页分批识别。
type RemoteOCRClient struct {
	cfg        config.OCRProperties
	httpClient *http.Client
}

type ocrRecognizeResponse struct {
	Text  string `json:"text"`
	Pages []struct {
		Page int    `json:"page"`
		Text string `json:"text"`
	} `json:"pages"`
}

func NewRemoteOCRClient(cfg config.OCRProperties) *RemoteOCRClient {
	timeout := 120 * time.Second
	if cfg.TimeoutSeconds > 0 {
		timeout = time.Duration(cfg.TimeoutSeconds * float64(time.Second))
	}
	return &RemoteOCRClient{
		cfg: cfg,
		httpClient: &http.Client{
			Timeout: timeout,
			// 禁止自动跟随重定向，防止凭据转发与 SSRF 风险
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
}

func (c *RemoteOCRClient) IsConfigured() bool {
	return strings.TrimSpace(c.cfg.BaseURL) != ""
}

// ExtractText 实现 pipeline.OCRProvider 接口，用于图片或整份文件识别。
func (c *RemoteOCRClient) ExtractText(ctx context.Context, filename string, data []byte) (string, error) {
	if !c.IsConfigured() {
		return "", web.ErrUnprocessable("knowledge_ocr_unavailable")
	}
	resp, err := c.postRecognize(ctx, filename, data, map[string]string{
		"skip_text_pages": "false",
	})
	if err != nil {
		return "", err
	}
	return strings.TrimSpace(resp.Text), nil
}

// ExtractPDFPages 实现 pipeline.PageOCRProvider 接口，按 MaxPagesPerBatch 分批识别稀疏 PDF 页。
func (c *RemoteOCRClient) ExtractPDFPages(ctx context.Context, filename string, data []byte, pages []int) (map[int]string, error) {
	if len(pages) == 0 {
		return map[int]string{}, nil
	}
	if !c.IsConfigured() {
		return nil, web.ErrUnprocessable("knowledge_ocr_unavailable")
	}
	batchSize := max(1, c.cfg.MaxPagesPerBatch)
	out := make(map[int]string, len(pages))
	for start := 0; start < len(pages); start += batchSize {
		end := min(len(pages), start+batchSize)
		batch := pages[start:end]
		parts := make([]string, len(batch))
		for i, p := range batch {
			parts[i] = strconv.Itoa(p)
		}
		resp, err := c.postRecognize(ctx, filename, data, map[string]string{
			"pages":           strings.Join(parts, ","),
			"skip_text_pages": "false",
		})
		if err != nil {
			return nil, err
		}
		for _, pageItem := range resp.Pages {
			if pageItem.Page > 0 {
				out[pageItem.Page] = strings.TrimSpace(pageItem.Text)
			}
		}
	}
	return out, nil
}

func (c *RemoteOCRClient) postRecognize(ctx context.Context, filename string, data []byte, fields map[string]string) (*ocrRecognizeResponse, error) {
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)

	part, err := writer.CreateFormFile("file", filename)
	if err != nil {
		return nil, err
	}
	if _, err := part.Write(data); err != nil {
		return nil, err
	}
	for k, v := range fields {
		if err := writer.WriteField(k, v); err != nil {
			return nil, err
		}
	}
	if err := writer.Close(); err != nil {
		return nil, err
	}

	endpoint := strings.TrimRight(strings.TrimSpace(c.cfg.BaseURL), "/") + "/v1/ocr/recognize"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, &body)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", writer.FormDataContentType())
	if apiKey := strings.TrimSpace(c.cfg.APIKey); apiKey != "" {
		req.Header.Set("Authorization", "Bearer "+apiKey)
	}

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, fmt.Errorf("knowledge_ocr_upstream_error: %w", err)
	}
	defer resp.Body.Close()

	respBytes, err := io.ReadAll(io.LimitReader(resp.Body, 8*1024*1024))
	if err != nil {
		return nil, fmt.Errorf("knowledge_ocr_upstream_error: %w", err)
	}
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("knowledge_ocr_upstream_error: status=%d", resp.StatusCode)
	}

	var parsed ocrRecognizeResponse
	if err := json.Unmarshal(respBytes, &parsed); err != nil {
		return nil, fmt.Errorf("knowledge_ocr_upstream_error: %w", err)
	}
	return &parsed, nil
}
