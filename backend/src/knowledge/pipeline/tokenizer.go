package parser

import (
	"strings"
	"sync"
	"unicode/utf8"

	"github.com/go-ego/gse"
)

// ChineseTokenizer 基于 gse 的并发安全中文分词器（懒加载词典）。
type ChineseTokenizer struct {
	once sync.Once
	seg  gse.Segmenter
}

// NewChineseTokenizer 创建中文分词器。
func NewChineseTokenizer() *ChineseTokenizer {
	return &ChineseTokenizer{}
}

func (t *ChineseTokenizer) ensureInit() {
	t.once.Do(func() {
		// 使用 gse 内置默认词典
		_ = t.seg.LoadDict()
	})
}

// TokenizeForTSVector 将中英文混合文本切分为空格分隔的词项，供 PostgreSQL to_tsvector('simple', ...) 索引与查询。
func (t *ChineseTokenizer) TokenizeForTSVector(text string) string {
	trimmed := strings.TrimSpace(text)
	if trimmed == "" {
		return ""
	}
	t.ensureInit()
	tokens := t.seg.CutSearch(trimmed, true)
	out := make([]string, 0, len(tokens))
	for _, tok := range tokens {
		s := strings.TrimSpace(tok)
		if s != "" {
			out = append(out, s)
		}
	}
	return strings.Join(out, " ")
}

// TextChunk 切片结果。
type TextChunk struct {
	Ordinal    int
	Content    string
	TokenCount int
	Locator    map[string]any
}

// EstimateTokens 粗略估算中英文混合文本 Token 数（中文字符约 1 token，英文按 4 字符 1 token）。
func EstimateTokens(text string) int {
	if text == "" {
		return 0
	}
	runes := utf8.RuneCountInString(text)
	bytes := len(text)
	if bytes > runes {
		// 含非 ASCII 字符，偏保守估算
		return max(1, runes)
	}
	return max(1, (bytes+3)/4)
}

// ChunkText 按目标 Token 窗口与重叠度切分文本。
func ChunkText(text string, maxTokens, overlapTokens int) []TextChunk {
	trimmed := strings.TrimSpace(text)
	if trimmed == "" {
		return nil
	}
	if maxTokens <= 0 {
		maxTokens = 400
	}
	if overlapTokens < 0 || overlapTokens >= maxTokens {
		overlapTokens = maxTokens / 5
	}

	runes := []rune(trimmed)
	// 按保守 1 rune ~ 1 token 窗口切分（对英文略小但稳定可控）
	step := max(1, maxTokens-overlapTokens)
	var chunks []TextChunk
	ordinal := 0
	for start := 0; start < len(runes); start += step {
		end := start + maxTokens
		if end > len(runes) {
			end = len(runes)
		}
		seg := strings.TrimSpace(string(runes[start:end]))
		if seg != "" {
			chunks = append(chunks, TextChunk{
				Ordinal:    ordinal,
				Content:    seg,
				TokenCount: EstimateTokens(seg),
				Locator: map[string]any{
					"start_char": start,
					"end_char":   end,
				},
			})
			ordinal++
		}
		if end == len(runes) {
			break
		}
	}
	return chunks
}
