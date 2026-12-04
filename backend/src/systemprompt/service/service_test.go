package systemprompt

import "testing"

func TestValidateKindAndContent(t *testing.T) {
	if err := ValidateKind("main"); err != nil {
		t.Fatalf("expected valid main kind, got %v", err)
	}
	if err := ValidateKind("compression"); err != nil {
		t.Fatalf("expected valid compression kind, got %v", err)
	}
	if err := ValidateKind("invalid"); err == nil {
		t.Fatal("expected error for invalid kind")
	}
	if _, err := ValidateContent("   "); err == nil {
		t.Fatal("expected error for blank content")
	}
	got, err := ValidateContent("  hello prompt  ")
	if err != nil || got != "hello prompt" {
		t.Fatalf("unexpected trimmed content: %q err=%v", got, err)
	}
}
