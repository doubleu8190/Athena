package pipeline

import (
	"bytes"
	"fmt"
	"strings"
	"testing"
)

// makeMinimalPDF generates a valid 1-page PDF 1.4 containing the given ASCII text (or empty stream if text == "").
func makeMinimalPDF(text string) []byte {
	var buf bytes.Buffer
	buf.WriteString("%PDF-1.4\n")
	offsets := make([]int, 6)

	writeObj := func(num int, body string) {
		offsets[num] = buf.Len()
		buf.WriteString(fmt.Sprintf("%d 0 obj\n%s\nendobj\n", num, body))
	}
	writeObj(1, "<< /Type /Catalog /Pages 2 0 R >>")
	writeObj(2, "<< /Type /Pages /Kids [3 0 R] /Count 1 >>")
	writeObj(3, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>")
	writeObj(4, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
	stream := ""
	if text != "" {
		stream = fmt.Sprintf("BT /F1 12 Tf 72 720 Td (%s) Tj ET", text)
	}
	writeObj(5, fmt.Sprintf("<< /Length %d >>\nstream\n%s\nendstream", len(stream), stream))

	xrefOffset := buf.Len()
	buf.WriteString("xref\n0 6\n0000000000 65535 f \n")
	for i := 1; i <= 5; i++ {
		buf.WriteString(fmt.Sprintf("%010d 00000 n \n", offsets[i]))
	}
	buf.WriteString(fmt.Sprintf("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n", xrefOffset))
	return buf.Bytes()
}

func TestPipelinePDFAndChunkerExtras(t *testing.T) {
	pdfBytes := makeMinimalPDF("Hello PDF World")
	if mt, err := ValidateUpload("doc.pdf", pdfBytes); err != nil || mt != "application/pdf" {
		t.Fatalf("ValidateUpload pdf failed: %q %v", mt, err)
	}

	parser := NewDocumentParserService()
	txt, err := parser.ExtractText("doc.pdf", pdfBytes)
	if err != nil || !strings.Contains(txt, "Hello PDF World") {
		t.Fatalf("ExtractText pdf failed: %q %v", txt, err)
	}

	chunks, err := parser.ExtractChunks("doc.pdf", pdfBytes, NewTextChunker(0, -1))
	if err != nil || len(chunks) == 0 || chunks[0].Page != 1 {
		t.Fatalf("ExtractChunks pdf failed: %+v %v", chunks, err)
	}

	// Empty PDF triggers OCR fallback in both ExtractText and ExtractChunks
	emptyPDF := makeMinimalPDF("")
	ocrParser := NewDocumentParserServiceWithOCR(fakeOCR{text: "# OCR Heading\nScanned text"})
	if ocrTxt, err := ocrParser.ExtractText("scan.pdf", emptyPDF); err != nil || !strings.Contains(ocrTxt, "Scanned text") {
		t.Fatalf("ExtractText empty pdf OCR failed: %q %v", ocrTxt, err)
	}
	if ocrChunks, err := ocrParser.ExtractChunks("scan.pdf", emptyPDF, NewTextChunker(100, 10)); err != nil || len(ocrChunks) == 0 {
		t.Fatalf("ExtractChunks empty pdf OCR failed: %+v %v", ocrChunks, err)
	}

	// TextChunker edge defaults + Count
	ch := NewTextChunker(0, 999)
	if ch.Count("abc") != 3 {
		t.Fatalf("Count mismatch")
	}
	if ch.Split("   ") != nil {
		t.Fatalf("empty split should be nil")
	}
	// CleanExtractedText empty
	if CleanExtractedText("") != "" {
		t.Fatalf("empty clean should be empty")
	}
	// Long header line > 80 runes
	if normalizeHeaderFooterLine(strings.Repeat("a", 90)) != "" {
		t.Fatalf("long header line should normalize to empty")
	}
	// Fewer than 3 nonempty pages
	if len(cleanPDFPages([]string{"p1", "p2"})) != 2 {
		t.Fatalf("expected 2 pages unchanged")
	}
}
