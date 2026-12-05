package pipeline

import (
	"archive/zip"
	"bytes"
	"context"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"strings"
	"testing"

	"github.com/xuri/excelize/v2"
)

type fakeOCR struct {
	text string
	err  error
}

func (f fakeOCR) ExtractText(context.Context, string, []byte) (string, error) {
	return f.text, f.err
}

func makeZipBytes(t *testing.T, entries map[string]string) []byte {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for k, v := range entries {
		w, err := zw.Create(k)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = w.Write([]byte(v))
	}
	_ = zw.Close()
	return buf.Bytes()
}

func makePNGBytes(t *testing.T) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, 4, 4))
	img.Set(0, 0, color.RGBA{R: 255, A: 255})
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func makeJPEGBytes(t *testing.T) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, 4, 4))
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, img, nil); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestValidateUploadAllTypes(t *testing.T) {
	if _, err := ValidateUpload("a.txt", nil); err == nil {
		t.Fatal("expected size invalid")
	}
	if mt, err := ValidateUpload("a.txt", []byte("hello")); err != nil || mt != "text/plain" {
		t.Fatalf("txt failed: %q %v", mt, err)
	}
	if _, err := ValidateUpload("a.txt", []byte{0xff, 0xfe}); err == nil {
		t.Fatal("expected encoding invalid")
	}
	if _, err := ValidateUpload("a.pdf", []byte("not pdf")); err == nil {
		t.Fatal("expected pdf signature invalid")
	}
	if _, err := ValidateUpload("a.pdf", []byte("%PDF-1.4 invalid")); err == nil {
		t.Fatal("expected pdf invalid")
	}
	if _, err := ValidateUpload("a.doc", []byte("x")); err == nil {
		t.Fatal("expected legacy unsupported")
	}
	if _, err := ValidateUpload("a.exe", []byte("x")); err == nil {
		t.Fatal("expected unsupported")
	}

	// PNG & JPEG
	pngBytes := makePNGBytes(t)
	jpgBytes := makeJPEGBytes(t)
	if mt, err := ValidateUpload("a.png", pngBytes); err != nil || mt != "image/png" {
		t.Fatalf("png failed: %q %v", mt, err)
	}
	if mt, err := ValidateUpload("a.jpg", jpgBytes); err != nil || mt != "image/jpeg" {
		t.Fatalf("jpg failed: %q %v", mt, err)
	}
	if _, err := ValidateUpload("a.png", []byte("not-png")); err == nil {
		t.Fatal("expected image signature invalid")
	}

	// Office archives: valid docx, encrypted, macro, traversal, missing required
	docx := makeZipBytes(t, map[string]string{
		"word/document.xml": `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Title</w:t></w:r></w:p><w:p><w:r><w:t>Body</w:t></w:r></w:p><w:tbl><w:tr><w:tc><w:p><w:r><w:t>Cell</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>`,
	})
	if mt, err := ValidateUpload("a.docx", docx); err != nil || !strings.Contains(mt, "wordprocessingml") {
		t.Fatalf("docx failed: %q %v", mt, err)
	}
	if _, err := ValidateUpload("a.docx", makeZipBytes(t, map[string]string{"EncryptionInfo": "x"})); err == nil {
		t.Fatal("expected encrypted")
	}
	if _, err := ValidateUpload("a.docx", makeZipBytes(t, map[string]string{"word/vbaProject.bin": "x"})); err == nil {
		t.Fatal("expected macro unsupported")
	}
	if _, err := ValidateUpload("a.docx", makeZipBytes(t, map[string]string{"../bad": "x"})); err == nil {
		t.Fatal("expected traversal invalid")
	}
	if _, err := ValidateUpload("a.docx", makeZipBytes(t, map[string]string{"other.xml": "x"})); err == nil {
		t.Fatal("expected missing required")
	}

	// PPTX
	pptx := makeZipBytes(t, map[string]string{
		"ppt/presentation.xml": `<p:presentation/>`,
		"ppt/slides/slide1.xml": `<p:sld><a:t>Slide One</a:t></p:sld>`,
	})
	if mt, err := ValidateUpload("a.pptx", pptx); err != nil || !strings.Contains(mt, "presentationml") {
		t.Fatalf("pptx failed: %q %v", mt, err)
	}

	// XLSX
	xf := excelize.NewFile()
	_ = xf.SetCellValue("Sheet1", "A1", "Header")
	_ = xf.SetCellValue("Sheet1", "A2", "Val")
	var xbuf bytes.Buffer
	_ = xf.Write(&xbuf)
	_ = xf.Close()
	if mt, err := ValidateUpload("a.xlsx", xbuf.Bytes()); err != nil || !strings.Contains(mt, "spreadsheetml") {
		t.Fatalf("xlsx failed: %q %v", mt, err)
	}
}

func TestPipelineExtractChunkTokenize(t *testing.T) {
	// Tokenizer & Keywords
	tok := NewChineseTokenizer()
	if tok.Tokenize("  ") != "" {
		t.Fatal("empty tokenize should be empty")
	}
	kw := tok.Keywords("请问 Go 1.26 和 PostgreSQL 的知识库检索如何工作？")
	if !strings.Contains(kw, "postgresql") {
		t.Fatalf("unexpected keywords: %q", kw)
	}

	// TextChunker (char & token)
	ch := NewTextChunker(20, 5)
	parts := ch.Split("line one\nline two\nline three\nline four")
	if len(parts) < 2 {
		t.Fatalf("expected multiple chunks: %+v", parts)
	}
	tch := NewTokenTextChunker(func(s string) int { return len(strings.Fields(s)) })
	if tch.Count("a b c") != 3 {
		t.Fatal("token count mismatch")
	}
	if len(tch.Split(strings.Repeat("word ", 600))) < 2 {
		t.Fatal("token chunker should split")
	}
	secs := ch.SplitSections("# Intro\nHello world\n## Next\nMore text")
	if len(secs) != 2 || secs[0].Heading != "Intro" || secs[1].Heading != "Next" {
		t.Fatalf("SplitSections unexpected: %+v", secs)
	}

	// DocumentParserService
	parser := NewDocumentParserService()
	if txt, err := parser.ExtractText("a.txt", nil); err != nil || txt != "" {
		t.Fatal("empty data should return empty")
	}
	if txt, err := parser.ExtractText("a.md", []byte("\uFEFF# Title\r\nTOC......12\n\n\nBody\x01")); err != nil || !strings.Contains(txt, "Body") {
		t.Fatalf("md extract failed: %q %v", txt, err)
	}
	if _, err := parser.ExtractText("a.pdf", []byte("bad")); err == nil {
		t.Fatal("expected pdf invalid")
	}
	if _, err := parser.ExtractText("a.docx", []byte("bad")); err == nil {
		t.Fatal("expected docx invalid")
	}
	if _, err := parser.ExtractText("a.xlsx", []byte("bad")); err == nil {
		t.Fatal("expected xlsx invalid")
	}
	if _, err := parser.ExtractText("a.pptx", []byte("bad")); err == nil {
		t.Fatal("expected pptx invalid")
	}

	// Valid DOCX, PPTX, XLSX, PNG, GIF/WEBP/BMP magic
	docx := makeZipBytes(t, map[string]string{
		"word/document.xml": `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Sec</w:t></w:r></w:p><w:p><w:r><w:t>Hello</w:t><w:tab/><w:br/><w:t>World</w:t></w:r></w:p></w:body></w:document>`,
	})
	if txt, err := parser.ExtractText("a.docx", docx); err != nil || !strings.Contains(txt, "Hello") {
		t.Fatalf("docx extract failed: %q %v", txt, err)
	}
	pptx := makeZipBytes(t, map[string]string{
		"ppt/slides/slide1.xml": `<p:sld><a:t>Hello Slide</a:t></p:sld>`,
	})
	pChunks, err := parser.ExtractChunks("a.pptx", pptx, NewTextChunker(100, 10))
	if err != nil || len(pChunks) != 1 || pChunks[0].Slide != 1 {
		t.Fatalf("pptx chunks failed: %+v %v", pChunks, err)
	}
	xf := excelize.NewFile()
	_ = xf.SetCellValue("Sheet1", "A1", "Col1")
	var xbuf bytes.Buffer
	_ = xf.Write(&xbuf)
	_ = xf.Close()
	xChunks, err := parser.ExtractChunks("a.xlsx", xbuf.Bytes(), NewTextChunker(100, 10))
	if err != nil || len(xChunks) != 1 || xChunks[0].Sheet != "Sheet1" {
		t.Fatalf("xlsx chunks failed: %+v %v", xChunks, err)
	}

	pngBytes := makePNGBytes(t)
	if txt, err := parser.ExtractText("a.png", pngBytes); err != nil || !strings.Contains(txt, "4x4") {
		t.Fatalf("png fallback failed: %q %v", txt, err)
	}
	if _, err := parser.ExtractText("a.gif", []byte("GIF89a1234")); err == nil {
		t.Fatal("expected ocr unavailable for gif")
	}
	ocrParser := NewDocumentParserServiceWithOCR(fakeOCR{text: "OCR Text"})
	if txt, err := ocrParser.ExtractText("a.png", pngBytes); err != nil || txt != "OCR Text" {
		t.Fatalf("ocr extract failed: %q %v", txt, err)
	}
	if !isImageMagic(".webp", []byte("RIFF1234WEBP")) || !isImageMagic(".bmp", []byte("BM12")) || !isImageMagic(".tif", []byte("II*\x00")) {
		t.Fatal("image magic checks failed")
	}

	// StripRepeatedHeadersFooters
	pages := []string{
		"Company Header\nBody 1\n第 1 页",
		"Company Header\nBody 2\n第 2 页",
		"Company Header\nBody 3\n第 3 页",
	}
	stripped := StripRepeatedHeadersFooters(pages)
	if strings.Contains(stripped, "Company Header") || !strings.Contains(stripped, "Body 2") {
		t.Fatalf("StripRepeatedHeadersFooters unexpected: %q", stripped)
	}
}
