package pipeline

import (
	"context"
	"strings"
	"testing"
)

type stubOCR struct{ text string }

func (s stubOCR) ExtractText(_ context.Context, _ string, _ []byte) (string, error) {
	return s.text, nil
}

func TestDocumentParserMagicAndOCR(t *testing.T) {
	p := NewDocumentParserService()
	if _, err := p.ExtractText("fake.pdf", []byte("not a pdf")); err == nil {
		t.Fatalf("expected error for invalid pdf magic")
	}
	if _, err := p.ExtractText("fake.docx", []byte("not a zip")); err == nil {
		t.Fatalf("expected error for invalid docx magic")
	}
	pngHeader := []byte{0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 0x00}
	if _, err := p.ExtractText("scan.png", pngHeader); err == nil {
		t.Fatalf("expected ocr unavailable error when no OCRProvider configured")
	}
	pWithOCR := NewDocumentParserServiceWithOCR(stubOCR{text: "扫描合同正文"})
	got, err := pWithOCR.ExtractText("scan.png", pngHeader)
	if err != nil || got != "扫描合同正文" {
		t.Fatalf("expected OCR text, got %q err=%v", got, err)
	}
}

func TestCleanExtractedTextAndStripHeadersFooters(t *testing.T) {
	raw := "第一章 总则 .......... 12\r\n\r\n\r\n正文内容\x00测试"
	cleaned := CleanExtractedText(raw)
	if strings.Contains(cleaned, "..........") || strings.Contains(cleaned, "\x00") || strings.Contains(cleaned, "\n\n\n") {
		t.Fatalf("unexpected cleaned text: %q", cleaned)
	}

	pages := []string{
		"机密文件 - 2026\n第一页正文\n第 1 页",
		"机密文件 - 2026\n第二页正文\n第 2 页",
		"机密文件 - 2026\n第三页正文\n第 3 页",
	}
	stripped := StripRepeatedHeadersFooters(pages)
	if strings.Contains(stripped, "机密文件") || strings.Contains(stripped, "第 1 页") {
		t.Fatalf("expected repeated header/footer stripped, got %q", stripped)
	}
	if !strings.Contains(stripped, "第一页正文") || !strings.Contains(stripped, "第三页正文") {
		t.Fatalf("body content lost: %q", stripped)
	}
}
