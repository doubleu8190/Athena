package pipeline

import (
	"archive/zip"
	"bytes"
	"context"
	"errors"
	"strings"
	"testing"

	"github.com/xuri/excelize/v2"
)

type errOCR struct {
	text string
	err  error
}

func (o errOCR) ExtractText(context.Context, string, []byte) (string, error) {
	return o.text, o.err
}

func TestPipelineFinalBranches(t *testing.T) {
	// 1. Keywords cap at 20 tokens
	tok := NewChineseTokenizer()
	var words []string
	for i := 0; i < 30; i++ {
		words = append(words, "token"+strings.Repeat("x", i%5+1)+string(rune('a'+i%26)))
	}
	if kw := tok.Keywords(strings.Join(words, " ")); len(strings.Fields(kw)) > 20 {
		t.Fatalf("expected <=20 keywords, got %d", len(strings.Fields(kw)))
	}

	// 2. DocumentParserService: empty data, invalid PDF/XLSX/DOCX/PPTX, image magic & OCR error
	p := NewDocumentParserService()
	if txt, err := p.ExtractText("a.txt", nil); err != nil || txt != "" {
		t.Fatalf("empty data unexpected: %q %v", txt, err)
	}
	for _, fn := range []string{"a.pdf", "a.xlsx", "a.docx", "a.pptx", "a.png"} {
		if _, err := p.ExtractText(fn, []byte("invalid")); err == nil {
			t.Fatalf("expected error for invalid %s", fn)
		}
	}
	// Image without OCR: gif/webp/bmp unsupported without OCR
	if _, err := p.ExtractText("a.gif", []byte("GIF89a\x01\x00")); err == nil {
		t.Fatal("expected knowledge_ocr_unavailable for gif without OCR")
	}
	if !isImageMagic(".webp", []byte("RIFF1234WEBP")) || !isImageMagic(".bmp", []byte("BM1234")) || !isImageMagic(".tiff", []byte("II*\x00")) || isImageMagic(".png", []byte("12")) {
		t.Fatal("isImageMagic unexpected")
	}
	// OCR error on image
	pErrOCR := NewDocumentParserServiceWithOCR(errOCR{err: errors.New("ocr down")})
	if _, err := pErrOCR.ExtractText("a.gif", []byte("GIF89a\x01\x00")); err == nil {
		t.Fatal("expected OCR error")
	}
	pOKOCR := NewDocumentParserServiceWithOCR(errOCR{text: "OCR text"})
	if txt, err := pOKOCR.ExtractText("a.gif", []byte("GIF89a\x01\x00")); err != nil || txt != "OCR text" {
		t.Fatalf("OCR gif failed: %q %v", txt, err)
	}

	// 3. ExtractChunks for XLSX (with Sheet) & PPTX (with Slide & table/tab/br XML) & DOCX (heading + table + missing target)
	ef := excelize.NewFile()
	_ = ef.SetCellValue("Sheet1", "A1", "Col1")
	_ = ef.SetCellValue("Sheet1", "B1", "Col2")
	var xBuf bytes.Buffer
	_ = ef.Write(&xBuf)
	_ = ef.Close()
	chunker := NewTextChunker(500, 50)
	xChunks, err := p.ExtractChunks("book.xlsx", xBuf.Bytes(), chunker)
	if err != nil || len(xChunks) == 0 || xChunks[0].Sheet != "Sheet1" {
		t.Fatalf("ExtractChunks xlsx failed: %+v %v", xChunks, err)
	}

	var pptBuf bytes.Buffer
	zw := zip.NewWriter(&pptBuf)
	w1, _ := zw.Create("ppt/slides/slide2.xml")
	_, _ = w1.Write([]byte(`<p:sld><a:tbl><a:tr><a:tc><a:t>Cell2</a:t></a:tc></a:tr></a:tbl></p:sld>`))
	w2, _ := zw.Create("ppt/slides/slide1.xml")
	_, _ = w2.Write([]byte(`<p:sld><a:p><a:pStyle val="Heading1"/><a:t>Slide1</a:t><a:tab/><a:br/><a:t>Body</a:t></a:p></p:sld>`))
	_ = zw.Close()
	pChunks, err := p.ExtractChunks("deck.pptx", pptBuf.Bytes(), chunker)
	if err != nil || len(pChunks) < 2 || pChunks[1].Slide != 2 {
		t.Fatalf("ExtractChunks pptx failed: %+v %v", pChunks, err)
	}

	// DOCX missing word/document.xml -> returns empty string, nil error
	var emptyDocx bytes.Buffer
	zw2 := zip.NewWriter(&emptyDocx)
	w3, _ := zw2.Create("other.xml")
	_, _ = w3.Write([]byte(`<x/>`))
	_ = zw2.Close()
	if txt, err := extractOOXMLText(emptyDocx.Bytes(), "word/document.xml"); err != nil || txt != "" {
		t.Fatalf("expected empty docx text, got %q %v", txt, err)
	}
	// Corrupt XML error
	if _, err := extractOfficeXML(strings.NewReader("<bad")); err == nil {
		t.Fatal("expected XML syntax error")
	}
	// Corrupt PDF
	if _, err := extractPDFPages([]byte("%PDF-1.7\ncorrupt")); err == nil {
		t.Fatal("expected PDF parse error")
	}
	if _, err := extractPDFPages([]byte("not-pdf")); err == nil {
		t.Fatal("expected knowledge_pdf_invalid")
	}
}
