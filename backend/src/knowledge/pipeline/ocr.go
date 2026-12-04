package parser

import "context"

// OCRProvider 为图片与扫描件预留的可插拔 OCR 接口。
type OCRProvider interface {
	ExtractImageText(ctx context.Context, data []byte, mimeType string) (text string, warnings []string, err error)
}

// NoopOCRProvider 默认空实现（不强依赖本地 PaddleOCR）。
type NoopOCRProvider struct{}

func (NoopOCRProvider) ExtractImageText(_ context.Context, _ []byte, _ string) (string, []string, error) {
	return "", []string{"ocr_disabled"}, nil
}
