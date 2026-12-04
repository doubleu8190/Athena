package parser

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"path/filepath"
	"sort"
	"strings"
	"unicode/utf8"

	"github.com/ledongthuc/pdf"
	"github.com/xuri/excelize/v2"
)

const (
	MaxExtractedTextBytes   = 10 * 1024 * 1024
	MaxArchiveExpandedBytes = 100 * 1024 * 1024
)

// ExtractResult 文档文本提取结果。
type ExtractResult struct {
	Text     string
	Warnings []string
}

// DocumentExtractor 纯 Go 多格式文档文本提取器。
type DocumentExtractor struct {
	ocr OCRProvider
}

// NewDocumentExtractor 创建文档提取器。
func NewDocumentExtractor(ocr OCRProvider) *DocumentExtractor {
	if ocr == nil {
		ocr = NoopOCRProvider{}
	}
	return &DocumentExtractor{ocr: ocr}
}

// Extract 根据文件名与 MIME 类型提取纯文本。
func (e *DocumentExtractor) Extract(ctx context.Context, filename, mimeType string, data []byte) (*ExtractResult, error) {
	ext := strings.ToLower(filepath.Ext(filename))
	mt := strings.ToLower(strings.TrimSpace(strings.Split(mimeType, ";")[0]))

	switch {
	case ext == ".pdf" || mt == "application/pdf":
		txt, err := extractPDF(data)
		if err != nil {
			return nil, err
		}
		return &ExtractResult{Text: txt}, nil

	case ext == ".docx" || mt == "application/vnd.openxmlformats-officedocument.wordprocessingml.document":
		txt, err := extractDOCX(data)
		if err != nil {
			return nil, err
		}
		return &ExtractResult{Text: txt}, nil

	case ext == ".xlsx" || mt == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet":
		txt, err := extractXLSX(data)
		if err != nil {
			return nil, err
		}
		return &ExtractResult{Text: txt}, nil

	case ext == ".pptx" || mt == "application/vnd.openxmlformats-officedocument.presentationml.presentation":
		txt, err := extractPPTX(data)
		if err != nil {
			return nil, err
		}
		return &ExtractResult{Text: txt}, nil

	case strings.HasPrefix(mt, "image/") || ext == ".png" || ext == ".jpg" || ext == ".jpeg" || ext == ".webp":
		txt, warns, err := e.ocr.ExtractImageText(ctx, data, mt)
		if err != nil {
			return nil, err
		}
		return &ExtractResult{Text: txt, Warnings: warns}, nil

	case ext == ".txt" || ext == ".md" || ext == ".markdown" || ext == ".csv" || ext == ".json" || ext == ".yaml" || ext == ".yml" || strings.HasPrefix(mt, "text/"):
		if !utf8.Valid(data) {
			return nil, errors.New("document_type_unsupported")
		}
		if len(data) > MaxExtractedTextBytes {
			return nil, errors.New("knowledge_extracted_text_limit")
		}
		return &ExtractResult{Text: string(data)}, nil

	default:
		return nil, errors.New("document_type_unsupported")
	}
}

func extractPDF(data []byte) (string, error) {
	r, err := pdf.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return "", fmt.Errorf("knowledge_parse_failed: %w", err)
	}
	var b strings.Builder
	numPages := r.NumPage()
	for i := 1; i <= numPages; i++ {
		p := r.Page(i)
		if p.V.IsNull() {
			continue
		}
		txt, err := p.GetPlainText(nil)
		if err != nil {
			continue
		}
		if strings.TrimSpace(txt) != "" {
			if b.Len() > 0 {
				b.WriteString("\n\n")
			}
			b.WriteString(strings.TrimSpace(txt))
		}
		if b.Len() > MaxExtractedTextBytes {
			return "", errors.New("knowledge_extracted_text_limit")
		}
	}
	return b.String(), nil
}

func extractDOCX(data []byte) (string, error) {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return "", fmt.Errorf("knowledge_parse_failed: %w", err)
	}
	var total uint64
	for _, f := range zr.File {
		total += f.UncompressedSize64
		if total > MaxArchiveExpandedBytes {
			return "", errors.New("knowledge_archive_expanded_size_limit")
		}
		if f.Name == "word/document.xml" {
			rc, err := f.Open()
			if err != nil {
				return "", err
			}
			raw, err := io.ReadAll(io.LimitReader(rc, MaxArchiveExpandedBytes))
			_ = rc.Close()
			if err != nil {
				return "", err
			}
			return extractXMLText(raw, "p"), nil
		}
	}
	return "", errors.New("knowledge_parse_failed")
}

func extractPPTX(data []byte) (string, error) {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return "", fmt.Errorf("knowledge_parse_failed: %w", err)
	}
	var slides []*zip.File
	var total uint64
	for _, f := range zr.File {
		total += f.UncompressedSize64
		if total > MaxArchiveExpandedBytes {
			return "", errors.New("knowledge_archive_expanded_size_limit")
		}
		if strings.HasPrefix(f.Name, "ppt/slides/slide") && strings.HasSuffix(f.Name, ".xml") {
			slides = append(slides, f)
		}
	}
	sort.Slice(slides, func(i, j int) bool { return slides[i].Name < slides[j].Name })
	var b strings.Builder
	for _, sf := range slides {
		rc, err := sf.Open()
		if err != nil {
			continue
		}
		raw, err := io.ReadAll(io.LimitReader(rc, MaxArchiveExpandedBytes))
		_ = rc.Close()
		if err != nil {
			continue
		}
		txt := extractXMLText(raw, "p")
		if strings.TrimSpace(txt) != "" {
			if b.Len() > 0 {
				b.WriteString("\n\n")
			}
			b.WriteString(txt)
		}
	}
	return b.String(), nil
}

func extractXLSX(data []byte) (string, error) {
	f, err := excelize.OpenReader(bytes.NewReader(data))
	if err != nil {
		return "", fmt.Errorf("knowledge_parse_failed: %w", err)
	}
	defer f.Close()

	var b strings.Builder
	for _, sheet := range f.GetSheetList() {
		rows, err := f.GetRows(sheet)
		if err != nil {
			continue
		}
		if len(rows) == 0 {
			continue
		}
		if b.Len() > 0 {
			b.WriteString("\n\n")
		}
		b.WriteString("# ")
		b.WriteString(sheet)
		b.WriteByte('\n')
		for _, row := range rows {
			line := strings.TrimSpace(strings.Join(row, " | "))
			if line != "" {
				b.WriteString(line)
				b.WriteByte('\n')
			}
			if b.Len() > MaxExtractedTextBytes {
				return "", errors.New("knowledge_extracted_text_limit")
			}
		}
	}
	return strings.TrimSpace(b.String()), nil
}

func extractXMLText(raw []byte, blockTag string) string {
	dec := xml.NewDecoder(bytes.NewReader(raw))
	var b strings.Builder
	var cur strings.Builder
	for {
		tok, err := dec.Token()
		if err != nil {
			break
		}
		switch t := tok.(type) {
		case xml.CharData:
			cur.Write(t)
		case xml.EndElement:
			if t.Name.Local == blockTag {
				line := strings.TrimSpace(cur.String())
				if line != "" {
					if b.Len() > 0 {
						b.WriteByte('\n')
					}
					b.WriteString(line)
				}
				cur.Reset()
			}
		}
	}
	if rem := strings.TrimSpace(cur.String()); rem != "" {
		if b.Len() > 0 {
			b.WriteByte('\n')
		}
		b.WriteString(rem)
	}
	return b.String()
}
