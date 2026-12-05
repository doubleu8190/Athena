package service

import (
	"strings"
	"testing"
)

func TestSanitizeGeneratedTitle(t *testing.T) {
	cases := []struct {
		name string
		in   string
		want string
	}{
		{name: "empty", in: "   \n\t ", want: ""},
		{name: "quotes_and_punct", in: "  “《项目周报自动生成》。”  ", want: "项目周报自动生成"},
		{name: "brackets_and_newlines", in: "「分析\n销售\t数据！」", want: "分析 销售 数据"},
		{name: "truncate_20_runes", in: "一二三四五六七八九十一二三四五六七八九十甲乙丙", want: "一二三四五六七八九十一二三四五六七八九十"},
		{name: "trailing_punct_after_truncate", in: "一二三四五六七八九十一二三四五六七八九，甲", want: "一二三四五六七八九十一二三四五六七八九"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := SanitizeGeneratedTitle(tc.in)
			if got != tc.want {
				t.Fatalf("SanitizeGeneratedTitle(%q) = %q, want %q", tc.in, got, tc.want)
			}
		})
	}
}

func TestFallbackTitleFromMessage(t *testing.T) {
	in := "  请帮我总结\n今天的会议纪要，并且生成一份不超过二十字的标题，谢谢！  "
	got := FallbackTitleFromMessage(in)
	if len([]rune(got)) != AutoTitleFallbackMaxChars {
		t.Fatalf("expected %d runes, got %d (%q)", AutoTitleFallbackMaxChars, len([]rune(got)), got)
	}
	if strings.Contains(got, "\n") {
		t.Fatalf("expected collapsed whitespace, got %q", got)
	}
}

func TestBuildAutoTitleUserPrompt(t *testing.T) {
	got := BuildAutoTitleUserPrompt("  帮我写个脚本  ")
	if !strings.Contains(got, "<用户首条消息>\n帮我写个脚本\n</用户首条消息>") {
		t.Fatalf("unexpected prompt: %q", got)
	}
}
