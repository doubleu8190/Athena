package pipeline

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/xml"
	"fmt"
	"io"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"unicode"

	"athena-golang/src/web"

	"github.com/go-ego/gse"
	"github.com/ledongthuc/pdf"
	"github.com/xuri/excelize/v2"
)

// OCRProvider 可插拔图片/扫描件 OCR 接口（与 README 约定一致）。
type OCRProvider interface {
	ExtractText(ctx context.Context, filename string, data []byte) (string, error)
}

// PageOCRProvider 可选按页 OCR 接口，用于混合型 PDF 仅对稀疏页执行分批 OCR 兜底。
type PageOCRProvider interface {
	OCRProvider
	ExtractPDFPages(ctx context.Context, filename string, data []byte, pages []int) (map[int]string, error)
}

var (
	identifierRe   = regexp.MustCompile(`[A-Za-z][A-Za-z0-9_.:/+-]*|\d+(?:\.\d+)+`)
	headingRe      = regexp.MustCompile(`^#{1,6}[ 	]+(.+)$`)
	slideFileRe    = regexp.MustCompile(`^ppt/slides/slide([1-9][0-9]*)\.xml$`)
	tocDotLeaderRe = regexp.MustCompile(`(?m)[\.·…]{4,}\s*\d+\s*$`)
	multiBlankRe   = regexp.MustCompile(`\n{3,}`)
	pageNumLineRe  = regexp.MustCompile(`^(?:第?\s*\d+\s*页(?:\s*/\s*共?\s*\d+\s*页)?|\d+\s*/\s*\d+|-\s*\d+\s*-|\d+)$`)
)

// ChineseTokenizer 对应 ChineseTokenizer.java，基于 gse 进行中文与英文混合分词。
type ChineseTokenizer struct {
	once sync.Once
	seg  gse.Segmenter
}

func NewChineseTokenizer() *ChineseTokenizer {
	return &ChineseTokenizer{}
}

func (t *ChineseTokenizer) Tokenize(text string) string {
	trimmed := strings.TrimSpace(text)
	if trimmed == "" {
		return ""
	}
	t.once.Do(func() {
		_ = t.seg.LoadDictEmbed("zh")
	})
	tokens := append(t.seg.CutSearch(trimmed, true), identifierRe.FindAllString(trimmed, -1)...)
	seen := make(map[string]bool, len(tokens))
	out := make([]string, 0, len(tokens))
	for _, tok := range tokens {
		normalized := strings.ToLower(strings.TrimSpace(tok))
		if normalized != "" && !seen[normalized] {
			seen[normalized] = true
			out = append(out, normalized)
		}
	}
	return strings.Join(out, " ")
}

// Keywords returns a bounded set of meaningful full-text search terms.
func (t *ChineseTokenizer) Keywords(text string) string {
	tokens := strings.Fields(t.Tokenize(text))
	keywords := make([]string, 0, min(20, len(tokens)))
	const stopwords = " 的 了 在 是 和 与 及 或 也 都 就 中 里 着 过 把 被 对 从 到 为 之 其 这 那 什么 怎么 怎样 如何 多少 是否 请问 哪些 哪个 吗 呢 啊 吧 the an is are was were be of to in for on with at by from as and or if that this these those it what which who where when why how "
	for _, token := range tokens {
		if strings.Contains(stopwords, " "+token+" ") || !strings.ContainsFunc(token, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) }) {
			continue
		}
		keywords = append(keywords, token)
		if len(keywords) == 20 {
			break
		}
	}
	return strings.Join(keywords, " ")
}

// TextChunker 对应 TextChunker.java，按字符窗口与重叠滑窗切分文档文本。
type TextChunker struct {
	ChunkSize    int
	ChunkOverlap int
	countTokens  func(string) int
}

func NewTextChunker(chunkSize, chunkOverlap int) *TextChunker {
	if chunkSize <= 0 {
		chunkSize = 800
	}
	if chunkOverlap < 0 || chunkOverlap >= chunkSize {
		chunkOverlap = min(120, chunkSize/4)
	}
	return &TextChunker{ChunkSize: chunkSize, ChunkOverlap: chunkOverlap}
}

func NewTokenTextChunker(count func(string) int) *TextChunker {
	return &TextChunker{ChunkSize: 512, ChunkOverlap: 64, countTokens: count}
}

func (c *TextChunker) Count(text string) int {
	if c.countTokens != nil {
		return c.countTokens(text)
	}
	return len([]rune(text))
}

func (c *TextChunker) Split(text string) []string {
	norm := strings.TrimSpace(strings.ReplaceAll(text, "\r\n", "\n"))
	if norm == "" {
		return nil
	}
	runes := []rune(norm)
	var chunks []string
	for start := 0; start < len(runes); {
		end := min(len(runes), start+c.ChunkSize)
		if c.countTokens != nil {
			available := len(runes) - start
			bound := min(available, c.ChunkSize)
			for bound < available && c.Count(string(runes[start:start+bound])) <= c.ChunkSize {
				bound = min(available, 2*bound)
			}
			end = start + sort.Search(bound, func(size int) bool {
				return c.Count(string(runes[start:start+size+1])) > c.ChunkSize
			})
			end = max(end, start+1)
		}
		if end < len(runes) {
			// Prefer a paragraph boundary near the end of the available window.
			for i := end - 1; i > start+(end-start)*3/4; i-- {
				if runes[i] == '\n' {
					end = i + 1
					break
				}
			}
		}
		if part := strings.TrimSpace(string(runes[start:end])); part != "" {
			chunks = append(chunks, part)
		}
		if end == len(runes) {
			break
		}
		overlap := min(c.ChunkOverlap, end-start-1)
		if c.countTokens != nil {
			overlap = sort.Search(end-start, func(size int) bool {
				return c.Count(string(runes[end-size-1:end])) > c.ChunkOverlap
			})
		}
		start = max(start+1, end-overlap)
	}
	return chunks
}

// Chunk retains the section context used by keyword and vector indexing.
type Chunk struct {
	Content string
	Heading string
	Page    int
	Slide   int
	Sheet   string
}

func (c *TextChunker) SplitSections(text string) []Chunk {
	var chunks []Chunk
	var section strings.Builder
	heading := ""
	flush := func() {
		for _, piece := range c.Split(section.String()) {
			chunks = append(chunks, Chunk{Content: piece, Heading: heading})
		}
		section.Reset()
	}
	for _, line := range strings.Split(strings.ReplaceAll(text, "\r\n", "\n"), "\n") {
		if match := headingRe.FindStringSubmatch(strings.TrimSpace(line)); match != nil {
			flush()
			heading = strings.TrimSpace(match[1])
			continue
		}
		section.WriteString(line)
		section.WriteByte('\n')
	}
	flush()
	return chunks
}

// DocumentParserService 对应 DocumentParserService.java，纯 Go 解析 TXT/MD/CSV/JSON/PDF/DOCX/XLSX/PPTX，并支持可插拔 OCRProvider。
type DocumentParserService struct {
	ocrProvider  OCRProvider
	minTextChars int
}

func NewDocumentParserService() *DocumentParserService {
	return &DocumentParserService{minTextChars: 20}
}

func NewDocumentParserServiceWithOCR(provider OCRProvider) *DocumentParserService {
	return &DocumentParserService{ocrProvider: provider, minTextChars: 20}
}

func NewDocumentParserServiceWithOCRConfig(provider OCRProvider, minTextChars int) *DocumentParserService {
	if minTextChars < 0 {
		minTextChars = 20
	}
	return &DocumentParserService{ocrProvider: provider, minTextChars: minTextChars}
}

func (p *DocumentParserService) ExtractText(filename string, data []byte) (string, error) {
	if len(data) == 0 {
		return "", nil
	}
	ext := strings.ToLower(filepath.Ext(filename))
	switch ext {
	case ".txt", ".md", ".csv", ".json", ".log":
		return CleanExtractedText(string(data)), nil
	case ".pdf":
		if !bytes.HasPrefix(data, []byte("%PDF-")) {
			return "", web.ErrUnprocessable("knowledge_pdf_invalid")
		}
		pages, err := extractPDFPagesRaw(data)
		if err != nil {
			return "", err
		}
		if p.ocrProvider != nil {
			if pageOCR, ok := p.ocrProvider.(PageOCRProvider); ok {
				if err := p.fillSparsePDFPages(context.Background(), pageOCR, filename, data, pages); err != nil {
					return "", err
				}
				return CleanExtractedText(strings.Join(cleanPDFPages(pages), "\n\n")), nil
			}
		}
		cleaned := CleanExtractedText(strings.Join(cleanPDFPages(pages), "\n\n"))
		if cleaned == "" && p.ocrProvider != nil {
			ocrText, ocrErr := p.ocrProvider.ExtractText(context.Background(), filename, data)
			if ocrErr != nil {
				return "", ocrErr
			}
			return CleanExtractedText(ocrText), nil
		}
		return cleaned, nil
	case ".xlsx":
		if !isZipMagic(data) {
			return "", web.ErrUnprocessable("knowledge_office_archive_invalid")
		}
		txt, err := extractXLSXText(data)
		if err != nil {
			return "", err
		}
		return CleanExtractedText(txt), nil
	case ".docx":
		if !isZipMagic(data) {
			return "", web.ErrUnprocessable("knowledge_office_archive_invalid")
		}
		txt, err := extractOOXMLText(data, "word/document.xml")
		if err != nil {
			return "", err
		}
		return CleanExtractedText(txt), nil
	case ".pptx":
		if !isZipMagic(data) {
			return "", web.ErrUnprocessable("knowledge_office_archive_invalid")
		}
		txt, err := extractPPTXText(data)
		if err != nil {
			return "", err
		}
		return CleanExtractedText(txt), nil
	case ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".tif", ".tiff":
		if !isImageMagic(ext, data) {
			return "", web.ErrUnprocessable("knowledge_image_invalid")
		}
		if p.ocrProvider == nil {
			if ext != ".png" && ext != ".jpg" && ext != ".jpeg" {
				return "", web.ErrUnprocessable("knowledge_ocr_unavailable")
			}
			info, format, err := imageDimensions(ext, data)
			if err != nil {
				return "", err
			}
			return fmt.Sprintf("Image (image/%s, %dx%d)", format, info.Width, info.Height), nil
		}
		ocrText, err := p.ocrProvider.ExtractText(context.Background(), filename, data)
		if err != nil {
			return "", err
		}
		return CleanExtractedText(ocrText), nil
	default:
		return CleanExtractedText(string(data)), nil
	}
}

func isZipMagic(data []byte) bool {
	return len(data) >= 4 && data[0] == 'P' && data[1] == 'K' && (data[2] == 3 || data[2] == 5 || data[2] == 7)
}

func isImageMagic(ext string, data []byte) bool {
	if len(data) < 4 {
		return false
	}
	switch ext {
	case ".png":
		return len(data) >= 8 && bytes.Equal(data[:8], []byte{0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a})
	case ".jpg", ".jpeg":
		return data[0] == 0xFF && data[1] == 0xD8 && data[2] == 0xFF
	case ".gif":
		return bytes.HasPrefix(data, []byte("GIF87a")) || bytes.HasPrefix(data, []byte("GIF89a"))
	case ".webp":
		return len(data) >= 12 && bytes.Equal(data[:4], []byte("RIFF")) && bytes.Equal(data[8:12], []byte("WEBP"))
	case ".bmp":
		return data[0] == 'B' && data[1] == 'M'
	default:
		return true
	}
}

// CleanExtractedText 对应 DocumentParserService.cleanExtractedText：清洗目录点线、控制字符与多余空行。
func CleanExtractedText(raw string) string {
	if raw == "" {
		return ""
	}
	text := strings.ReplaceAll(raw, "\r\n", "\n")
	text = strings.ReplaceAll(text, "\r", "\n")
	text = strings.TrimPrefix(text, "\uFEFF")
	text = tocDotLeaderRe.ReplaceAllString(text, "")
	var sb strings.Builder
	sb.Grow(len(text))
	for _, r := range text {
		if r == '\n' || r == '\t' || !unicode.IsControl(r) {
			sb.WriteRune(r)
		}
	}
	cleaned := multiBlankRe.ReplaceAllString(sb.String(), "\n\n")
	return strings.TrimSpace(cleaned)
}

// StripRepeatedHeadersFooters 对应 DocumentParserService.stripRepeatedHeadersFooters：移除多页 PDF 重复页眉页脚与孤立页码。
func StripRepeatedHeadersFooters(pages []string) string {
	return strings.Join(cleanPDFPages(pages), "\n\n")
}

func cleanPDFPages(pages []string) []string {
	firstCount, lastCount := map[string]int{}, map[string]int{}
	pageLines := make([][]string, len(pages))
	first, last := make([]int, len(pages)), make([]int, len(pages))
	nonempty := 0
	for i, page := range pages {
		lines := strings.Split(page, "\n")
		pageLines[i] = lines
		first[i], last[i] = -1, -1
		for j, line := range lines {
			if strings.TrimSpace(line) == "" {
				continue
			}
			if first[i] < 0 {
				first[i] = j
			}
			last[i] = j
		}
		if first[i] < 0 {
			continue
		}
		nonempty++
		firstCount[normalizeHeaderFooterLine(lines[first[i]])]++
		if last[i] > first[i] {
			lastCount[normalizeHeaderFooterLine(lines[last[i]])]++
		}
	}
	if nonempty < 3 {
		return pages
	}
	threshold := (3*nonempty + 4) / 5
	out := make([]string, len(pages))
	for i, lines := range pageLines {
		start, end := first[i], last[i]
		if start < 0 {
			continue
		}
		if end > start {
			header, footer := normalizeHeaderFooterLine(lines[start]), normalizeHeaderFooterLine(lines[end])
			if (header != "" && firstCount[header] >= threshold) || pageNumLineRe.MatchString(strings.TrimSpace(lines[start])) {
				start++
			}
			if (footer != "" && lastCount[footer] >= threshold) || pageNumLineRe.MatchString(strings.TrimSpace(lines[end])) {
				end--
			}
		}
		if start <= end {
			out[i] = strings.TrimSpace(strings.Join(lines[start:end+1], "\n"))
		}
	}
	return out
}

func normalizeHeaderFooterLine(line string) string {
	line = strings.TrimSpace(line)
	if len([]rune(line)) > 80 {
		return ""
	}
	var sb strings.Builder
	for _, r := range line {
		if unicode.IsDigit(r) {
			sb.WriteByte('#')
		} else {
			sb.WriteRune(unicode.ToLower(r))
		}
	}
	return sb.String()
}

func extractPDFText(data []byte) (string, error) {
	pages, err := extractPDFPages(data)
	return strings.Join(pages, "\n\n"), err
}

func extractPDFPages(data []byte) ([]string, error) {
	pages, err := extractPDFPagesRaw(data)
	if err != nil {
		return nil, err
	}
	return cleanPDFPages(pages), nil
}

func extractPDFPagesRaw(data []byte) ([]string, error) {
	if !bytes.HasPrefix(data, []byte("%PDF-")) {
		return nil, web.ErrUnprocessable("knowledge_pdf_invalid")
	}
	r, err := pdf.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return nil, err
	}
	if r.NumPage() > maxPDFPages {
		return nil, web.ErrUnprocessable("knowledge_pdf_page_limit")
	}
	pages := make([]string, r.NumPage())
	extractedChars := 0
	for i := range pages {
		page := r.Page(i + 1)
		if page.V.IsNull() {
			continue
		}
		txt, err := page.GetPlainText(nil)
		if err != nil {
			return nil, err
		}
		pages[i] = CleanExtractedText(txt)
		extractedChars += len([]rune(pages[i]))
		if extractedChars > maxExtractedChars {
			return nil, web.ErrUnprocessable("knowledge_extracted_text_limit")
		}
	}
	return pages, nil
}

func (p *DocumentParserService) fillSparsePDFPages(ctx context.Context, pageOCR PageOCRProvider, filename string, data []byte, pages []string) error {
	var sparsePages []int
	for i, pageText := range pages {
		if len([]rune(strings.TrimSpace(pageText))) < p.minTextChars {
			sparsePages = append(sparsePages, i+1)
		}
	}
	if len(sparsePages) == 0 {
		return nil
	}
	ocrMap, err := pageOCR.ExtractPDFPages(ctx, filename, data, sparsePages)
	if err != nil {
		return err
	}
	for pageNo, ocrText := range ocrMap {
		if pageNo >= 1 && pageNo <= len(pages) {
			if cleaned := CleanExtractedText(ocrText); cleaned != "" {
				pages[pageNo-1] = cleaned
			}
		}
	}
	return nil
}

// ExtractChunks preserves the source region of each chunk for retrieval.
func (p *DocumentParserService) ExtractChunks(filename string, data []byte, chunker *TextChunker) ([]Chunk, error) {
	ext := strings.ToLower(filepath.Ext(filename))
	if ext == ".pdf" && len(data) > 0 {
		rawPages, err := extractPDFPagesRaw(data)
		if err != nil {
			return nil, err
		}
		if p.ocrProvider != nil {
			if pageOCR, ok := p.ocrProvider.(PageOCRProvider); ok {
				if err := p.fillSparsePDFPages(context.Background(), pageOCR, filename, data, rawPages); err != nil {
					return nil, err
				}
			}
		}
		pages := cleanPDFPages(rawPages)
		var chunks []Chunk
		for i, page := range pages {
			for _, text := range chunker.Split(page) {
				chunks = append(chunks, Chunk{Content: text, Page: i + 1})
			}
		}
		if len(chunks) > 0 || p.ocrProvider == nil {
			return chunks, nil
		}
		if _, isPageOCR := p.ocrProvider.(PageOCRProvider); isPageOCR {
			return chunks, nil
		}
		text, err := p.ocrProvider.ExtractText(context.Background(), filename, data)
		return chunker.SplitSections(CleanExtractedText(text)), err
	}
	text, err := p.ExtractText(filename, data)
	if err != nil {
		return nil, err
	}
	if len([]rune(text)) > maxExtractedChars {
		return nil, web.ErrUnprocessable("knowledge_extracted_text_limit")
	}
	chunks := chunker.SplitSections(text)
	for i := range chunks {
		switch ext {
		case ".xlsx":
			chunks[i].Sheet = chunks[i].Heading
			chunks[i].Heading = ""
		case ".pptx":
			ordinal, err := strconv.Atoi(strings.TrimPrefix(chunks[i].Heading, "Slide "))
			if err == nil {
				chunks[i].Slide = ordinal
				chunks[i].Heading = ""
			}
		}
	}
	return chunks, nil
}

func extractXLSXText(data []byte) (string, error) {
	f, err := excelize.OpenReader(bytes.NewReader(data))
	if err != nil {
		return "", err
	}
	defer f.Close()
	var sb strings.Builder
	for _, sheet := range f.GetSheetList() {
		rows, err := f.GetRows(sheet)
		if err != nil {
			continue
		}
		sb.WriteString("# ")
		sb.WriteString(sheet)
		sb.WriteByte('\n')
		for _, row := range rows {
			sb.WriteString(strings.Join(row, "\t"))
			sb.WriteByte('\n')
		}
	}
	return sb.String(), nil
}

func extractOOXMLText(data []byte, target string) (string, error) {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return "", err
	}
	for _, f := range zr.File {
		if f.Name == target {
			rc, err := f.Open()
			if err != nil {
				return "", err
			}
			defer rc.Close()
			return extractOfficeXML(rc)
		}
	}
	return "", nil
}

func extractPPTXText(data []byte) (string, error) {
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return "", err
	}
	type slide struct {
		ordinal int
		file    *zip.File
	}
	var slides []slide
	for _, file := range zr.File {
		if match := slideFileRe.FindStringSubmatch(file.Name); match != nil {
			ordinal, err := strconv.Atoi(match[1])
			if err != nil {
				return "", err
			}
			slides = append(slides, slide{ordinal: ordinal, file: file})
		}
	}
	sort.Slice(slides, func(i, j int) bool { return slides[i].ordinal < slides[j].ordinal })
	var out strings.Builder
	for _, slide := range slides {
		rc, err := slide.file.Open()
		if err != nil {
			return "", err
		}
		content, err := extractOfficeXML(rc)
		_ = rc.Close()
		if err != nil {
			return "", err
		}
		if strings.TrimSpace(content) != "" {
			out.WriteString("# Slide " + strconv.Itoa(slide.ordinal) + "\n")
			out.WriteString(content)
			out.WriteByte('\n')
		}
	}
	return out.String(), nil
}

func extractOfficeXML(r io.Reader) (string, error) {
	dec := xml.NewDecoder(r)
	var out strings.Builder
	inText := false
	tableDepth := 0
	for {
		token, err := dec.Token()
		if err == io.EOF {
			return out.String(), nil
		}
		if err != nil {
			return "", err
		}
		switch tag := token.(type) {
		case xml.StartElement:
			switch tag.Name.Local {
			case "t":
				inText = true
			case "pStyle":
				if tableDepth == 0 {
					for _, attr := range tag.Attr {
						if attr.Name.Local == "val" && strings.HasPrefix(strings.ToLower(attr.Value), "heading") {
							out.WriteString("\n# ")
							break
						}
					}
				}
			case "tbl":
				tableDepth++
			case "tab":
				out.WriteByte('\t')
			case "br":
				out.WriteByte('\n')
			}
		case xml.EndElement:
			switch tag.Name.Local {
			case "t":
				inText = false
			case "tbl":
				tableDepth--
			case "p":
				if tableDepth == 0 {
					out.WriteByte('\n')
				}
			case "tc":
				out.WriteByte('\t')
			case "tr":
				out.WriteByte('\n')
			}
		case xml.CharData:
			if inText {
				out.Write([]byte(tag))
			}
		}
	}
}
