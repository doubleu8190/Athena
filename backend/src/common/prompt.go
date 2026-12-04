package common

import (
	"regexp"
	"strings"
	"unicode"
)

var promptBoundaryTags = regexp.MustCompile(`(?i)<\s*/?\s*(?:athena_reference_context|project_instructions|user_work_profile|user_explicit_memories|conversation_summary|knowledge_context|available_skills|transcript_to_summarize|system)\b[^>]*>`)

func WrapPromptReference(tag, content string) string {
	content = strings.ReplaceAll(strings.ReplaceAll(content, "\r\n", "\n"), "\r", "\n")
	content = strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) && r != '\n' && r != '\t' {
			return -1
		}
		return r
	}, content))
	if content == "" {
		return ""
	}
	escape := strings.NewReplacer("<", "&lt;", ">", "&gt;")
	return "<" + tag + ">\n" + promptBoundaryTags.ReplaceAllStringFunc(content, escape.Replace) + "\n</" + tag + ">"
}
