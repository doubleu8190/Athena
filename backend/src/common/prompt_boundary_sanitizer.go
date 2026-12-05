package common

import (
	"regexp"
	"strings"
	"unicode"
)

const (
	ReferenceContextTag      = "athena_reference_context"
	ProjectInstructionsTag   = "project_instructions"
	UserWorkProfileTag       = "user_work_profile"
	UserExplicitMemoriesTag  = "user_explicit_memories"
	ConversationSummaryTag   = "conversation_summary"
	TranscriptToSummarizeTag = "transcript_to_summarize"
)

var reservedBoundaryTags = []string{
	ReferenceContextTag,
	ProjectInstructionsTag,
	UserWorkProfileTag,
	UserExplicitMemoriesTag,
	ConversationSummaryTag,
	TranscriptToSummarizeTag,
	"system",
}

// WrapTag 使用指定 XML 风格边界标签包裹不可信文本，并转义内容中可能逃逸边界的保留标签及目标标签。
func WrapTag(tagName, rawContent string) string {
	normalizedTag := strings.TrimSpace(tagName)
	if normalizedTag == "" || rawContent == "" {
		return ""
	}
	cleaned := strings.TrimSpace(stripDisallowedControlChars(normalizeLineEndings(rawContent)))
	if cleaned == "" {
		return ""
	}
	escaped := escapeBoundaryTags(cleaned, normalizedTag)
	return "<" + normalizedTag + ">\n" + escaped + "\n</" + normalizedTag + ">"
}

// SanitizeInlineField 将内联元数据字段清洗为单行文本：折叠换行与连续空白，移除控制字符，并按字符上限安全截断。
func SanitizeInlineField(raw string, maxChars int) string {
	if raw == "" {
		return ""
	}
	var sb strings.Builder
	sb.Grow(len(raw))
	prevSpace := false
	for _, r := range raw {
		if r == '\r' || r == '\n' || r == '\t' || unicode.IsSpace(r) {
			if !prevSpace && sb.Len() > 0 {
				sb.WriteByte(' ')
				prevSpace = true
			}
		} else if !unicode.IsControl(r) {
			sb.WriteRune(r)
			prevSpace = false
		}
	}
	collapsed := strings.TrimSpace(sb.String())
	if maxChars > 0 {
		runes := []rune(collapsed)
		if len(runes) > maxChars {
			return strings.TrimSpace(string(runes[:maxChars]))
		}
	}
	return collapsed
}

func normalizeLineEndings(text string) string {
	text = strings.ReplaceAll(text, "\r\n", "\n")
	return strings.ReplaceAll(text, "\r", "\n")
}

func stripDisallowedControlChars(text string) string {
	var sb strings.Builder
	sb.Grow(len(text))
	for _, r := range text {
		if r == '\n' || r == '\t' || !unicode.IsControl(r) {
			sb.WriteRune(r)
		}
	}
	return sb.String()
}

func escapeBoundaryTags(text, targetTag string) string {
	seen := make(map[string]struct{}, len(reservedBoundaryTags)+1)
	alts := make([]string, 0, len(reservedBoundaryTags)+1)
	for _, tag := range append(append([]string{}, reservedBoundaryTags...), targetTag) {
		t := strings.TrimSpace(tag)
		if t == "" {
			continue
		}
		if _, ok := seen[t]; ok {
			continue
		}
		seen[t] = struct{}{}
		alts = append(alts, regexp.QuoteMeta(t))
	}
	pattern := regexp.MustCompile(`(?i)<\s*/?\s*(?:` + strings.Join(alts, "|") + `)\b[^>]*>`)
	return pattern.ReplaceAllStringFunc(text, func(matched string) string {
		s := strings.ReplaceAll(matched, "<", "&lt;")
		return strings.ReplaceAll(s, ">", "&gt;")
	})
}
