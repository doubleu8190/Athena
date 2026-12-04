package llm_test

import (
	llm "athena-golang/src/llm/service"
	"testing"
)

func TestLLMProfileValidation(t *testing.T) {
	if _, err := llm.ValidateHTTPURL("https://api.openai.com/v1"); err != nil {
		t.Fatalf("expected valid https url: %v", err)
	}
	if _, err := llm.ValidateHTTPURL("ftp://bad.host"); err == nil {
		t.Fatal("expected invalid url for ftp scheme")
	}
	if err := llm.ValidateProfileBounds(128000, 4096, 30, 300, 8, "chat_completions", "cl100k_base"); err != nil {
		t.Fatalf("expected valid bounds: %v", err)
	}
	if err := llm.ValidateProfileBounds(128000, 4096, 30, 300, 8, "chat_completions", "bad_enc"); err == nil {
		t.Fatal("expected invalid tokenizer encoding")
	}
}
