package parser

import (
	"archive/zip"
	"bytes"
	"context"
	"strings"
	"testing"

	"github.com/xuri/excelize/v2"
)

func TestDocumentExtractorFormats(t *testing.T) {
	ext := NewDocumentExtractor(nil)
	ctx := context.Background()

	// 1. TXT
	resTxt, err := ext.Extract(ctx, "readme.md", "text/markdown", []byte("# Athena\n企业知识库"))
	if err != nil || !strings.Contains(resTxt.Text, "企业知识库") {
		t.Fatalf("unexpected txt extract: %+v err=%v", resTxt, err)
	}

	// 2. DOCX (动态构造最小 word/document.xml)
	var docxBuf bytes.Buffer
	zw := zip.NewWriter(&docxBuf)
	f, _ := zw.Create("word/document.xml")
	_, _ = f.Write([]byte(`<w:document><w:body><w:p><w:r><w:t>第一段</w:t></w:r></w:p><w:p><w:r><w:t>第二段</w:t></w:r></w:p></w:body></w:document>`))
	_ = zw.Close()
	resDocx, err := ext.Extract(ctx, "spec.docx", "", docxBuf.Bytes())
	if err != nil || !strings.Contains(resDocx.Text, "第一段") || !strings.Contains(resDocx.Text, "第二段") {
		t.Fatalf("unexpected docx extract: %+v err=%v", resDocx, err)
	}

	// 3. XLSX (动态构造 Excel)
	xf := excelize.NewFile()
	_ = xf.SetCellValue("Sheet1", "A1", "部门")
	_ = xf.SetCellValue("Sheet1", "B1", "预算")
	xlsxBytes, err := xf.WriteToBuffer()
	if err != nil {
		t.Fatal(err)
	}
	resXlsx, err := ext.Extract(ctx, "budget.xlsx", "", xlsxBytes.Bytes())
	if err != nil || !strings.Contains(resXlsx.Text, "部门 | 预算") {
		t.Fatalf("unexpected xlsx extract: %+v err=%v", resXlsx, err)
	}

	// 4. 图片走默认 NoopOCRProvider
	resImg, err := ext.Extract(ctx, "scan.png", "image/png", []byte("png-stub"))
	if err != nil || len(resImg.Warnings) != 1 || resImg.Warnings[0] != "ocr_disabled" {
		t.Fatalf("unexpected image ocr fallback: %+v err=%v", resImg, err)
	}
}

func TestTokenizerAndChunker(t *testing.T) {
	tok := NewChineseTokenizer()
	segmented := tok.TokenizeForTSVector("企业内部智能工作台支持混合检索")
	if !strings.Contains(segmented, " ") {
		t.Fatalf("expected space-separated tokens, got %q", segmented)
	}

	chunks := ChunkText(strings.Repeat("知识库切片测试内容。", 60), 100, 20)
	if len(chunks) < 2 {
		t.Fatalf("expected multiple chunks, got %d", len(chunks))
	}
}
