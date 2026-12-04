package preference

import (
	"strings"
	"testing"
)

func TestPreferenceValidators(t *testing.T) {
	if _, err := NormalizeCustomInstructions(strings.Repeat("a", MaxCustomInstructionsLength+1)); err == nil {
		t.Fatal("expected error when custom instructions exceed 2000 runes")
	}
	if got, err := NormalizeCustomInstructions("  偏好中文简洁回答  "); err != nil || got != "偏好中文简洁回答" {
		t.Fatalf("unexpected instructions: %q err=%v", got, err)
	}
	if _, err := NormalizeMemoryContent("   "); err == nil {
		t.Fatal("expected error for empty memory content")
	}
	if _, err := NormalizeMemoryContent(strings.Repeat("字", MaxUserMemoryContentLength+1)); err == nil {
		t.Fatal("expected error when memory content exceeds 500 runes")
	}
}
