package model

import (
	"strings"
	"testing"
)

func TestPreferenceModels(t *testing.T) {
	if got, err := ParseUserMemorySource("manual"); err != nil || got.Value() != "manual" {
		t.Fatalf("ParseUserMemorySource manual failed")
	}
	if got, err := ParseUserMemorySource("chat_explicit"); err != nil || got.Value() != "chat_explicit" {
		t.Fatalf("ParseUserMemorySource chat_explicit failed")
	}
	if _, err := ParseUserMemorySource("bad"); err == nil {
		t.Fatalf("expected error on bad source")
	}

	okInst := "Line1\nLine2\t!"
	if got, err := ValidateCustomInstructions(&okInst); err != nil || got != okInst {
		t.Fatalf("ValidateCustomInstructions failed: %q %v", got, err)
	}
	if _, err := ValidateCustomInstructions(nil); err == nil {
		t.Fatalf("expected error on nil instructions")
	}
	badCtrl := "a\x00b"
	if _, err := ValidateCustomInstructions(&badCtrl); err == nil {
		t.Fatalf("expected error on control char")
	}
	tooLong := strings.Repeat("a", MaxCustomInstructionsLength+1)
	if _, err := ValidateCustomInstructions(&tooLong); err == nil {
		t.Fatalf("expected error on too long instructions")
	}

	okMem := "  Prefer Go  "
	if got, err := ValidateUserMemoryContent(&okMem); err != nil || got != "Prefer Go" {
		t.Fatalf("ValidateUserMemoryContent failed: %q %v", got, err)
	}
	if _, err := ValidateUserMemoryContent(nil); err == nil {
		t.Fatalf("expected error on nil memory")
	}
	empty := "   "
	if _, err := ValidateUserMemoryContent(&empty); err == nil {
		t.Fatalf("expected error on empty memory")
	}
	if _, err := ValidateUserMemoryContent(&badCtrl); err == nil {
		t.Fatalf("expected error on control char in memory")
	}
}
