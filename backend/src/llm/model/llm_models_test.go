package model

import (
	"math"
	"strings"
	"testing"
	"time"

	"athena-golang/src/llm/entity"
)

func TestParseModelProfileUpdatePatch(t *testing.T) {
	// Invalid json / empty / unknown field / non-nullable null
	for _, raw := range []string{
		"{bad",
		"{}",
		`{"unknown_field":1}`,
		`{"name":null}`,
		`{"expected_version":0}`,
		`{"expected_version":"x"}`,
		`{"name":123}`,
		`{"base_url":123}`,
		`{"model":123}`,
		`{"api_key":123}`,
		`{"context_window_tokens":"bad"}`,
		`{"tokenizer_encoding":1}`,
		`{"supports_stream":"yes"}`,
		`{"supports_tools":"yes"}`,
		`{"supports_parallel_tool_calls":"yes"}`,
		`{"max_output_tokens":"bad"}`,
		`{"request_timeout_seconds":"bad"}`,
		`{"execution_timeout_seconds":"bad"}`,
		`{"max_concurrency":"bad"}`,
		`{"temperature":"bad"}`,
		`{"enabled":"bad"}`,
		`{"visible_to_users":"bad"}`,
		`{"scenario_label":1}`,
		`{"scenario_description":1}`,
		`{"supports_vision":"bad"}`,
	} {
		if _, err := ParseModelProfileUpdatePatch([]byte(raw)); err == nil {
			t.Fatalf("expected error for %s", raw)
		}
	}

	// Full valid patch
	full := `{
		"expected_version": 2,
		"name": "GPT",
		"base_url": "https://api.local/v1",
		"model": "gpt-4o",
		"api_key": "tok-123",
		"context_window_tokens": 128000,
		"tokenizer_encoding": "o200k_base",
		"supports_stream": true,
		"supports_tools": true,
		"supports_parallel_tool_calls": true,
		"max_output_tokens": 4096,
		"request_timeout_seconds": 60,
		"execution_timeout_seconds": 300,
		"max_concurrency": 4,
		"temperature": 0.7,
		"enabled": true,
		"visible_to_users": true,
		"scenario_label": "fast",
		"scenario_description": "desc",
		"supports_vision": true
	}`
	p, err := ParseModelProfileUpdatePatch([]byte(full))
	if err != nil || !p.HasUpdates() || p.ExpectedVersion == nil || *p.ExpectedVersion != 2 || p.Temperature == nil || *p.Temperature != 0.7 {
		t.Fatalf("ParseModelProfileUpdatePatch full failed: %+v %v", p, err)
	}

	// Nullable fields set to null
	nullPatch := `{"api_key":null,"temperature":null,"scenario_label":null,"scenario_description":null}`
	p2, err := ParseModelProfileUpdatePatch([]byte(nullPatch))
	if err != nil || !p2.HasAPIKey || p2.APIKey != nil || !p2.HasTemperature || p2.Temperature != nil {
		t.Fatalf("nullable patch failed: %+v %v", p2, err)
	}
}

func TestValidateProfileAndCompressionAndConverters(t *testing.T) {
	temp := 0.5
	lbl := "  Fast  "
	desc := "  Good  "
	v, err := ValidateProfileFields("GPT", "https://api.local:443/v1", "gpt-4o", 8192, "cl100k_base", true, true, true, 2048, 30, 120, 4, &temp, true, true, &lbl, &desc, true, true)
	if err != nil || *v.ScenarioLabel != "Fast" || *v.ScenarioDescription != "Good" {
		t.Fatalf("ValidateProfileFields valid failed: %+v %v", v, err)
	}

	badTemp := math.NaN()
	badLbl := "bad\x00lbl"
	longLbl := strings.Repeat("a", MaxScenarioLabelLength+1)
	emptyLbl := "   "
	if got, err := NormalizeOptionalScenarioText(&emptyLbl, 10); err != nil || got != nil {
		t.Fatalf("empty scenario text should normalize to nil")
	}
	if _, err := NormalizeOptionalScenarioText(&longLbl, MaxScenarioLabelLength); err == nil {
		t.Fatalf("expected error for long scenario label")
	}
	if _, err := ValidateProfileFields("", "https://a.local", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected name invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "", 100, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected model invalid")
	}
	if _, err := ValidateProfileFields("n", "http://a.local", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected https url required")
	}
	if _, err := ValidateProfileFields("n", "https://a.local?q=1", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected query rejected")
	}
	if _, err := ValidateProfileFields("n", "https://a.local:99999", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected bad port rejected")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 0, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected context window invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "bad_enc", true, true, false, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected encoding invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, false, true, 10, 10, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected parallel without tools invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, true, false, 100, 10, 10, 1, nil, true, true, nil, nil, false, true); err == nil {
		t.Fatalf("expected max output strictly less than context")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, true, false, 10, 0, 10, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected req timeout invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, true, false, 10, 10, 0, 1, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected exec timeout invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 0, nil, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected max concurrency invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 1, &badTemp, true, true, nil, nil, false, false); err == nil {
		t.Fatalf("expected bad temp invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, &badLbl, nil, false, false); err == nil {
		t.Fatalf("expected bad label invalid")
	}
	if _, err := ValidateProfileFields("n", "https://a.local", "m", 100, "o200k_base", true, true, false, 10, 10, 10, 1, nil, true, true, nil, &badLbl, false, false); err == nil {
		t.Fatalf("expected bad desc invalid")
	}

	// ValidateAPIKey
	if err := ValidateAPIKey("key-123"); err != nil {
		t.Fatalf("valid key failed: %v", err)
	}
	if err := ValidateAPIKey("   "); err == nil {
		t.Fatalf("expected empty key invalid")
	}
	if err := ValidateAPIKey(strings.Repeat("a", 20000)); err == nil {
		t.Fatalf("expected oversized key invalid")
	}

	// ValidateCompressionPolicy
	if err := ValidateCompressionPolicy("p1", 1000, 500, 200, 0.25, 0.1); err != nil {
		t.Fatalf("valid compression policy failed: %v", err)
	}
	if err := ValidateCompressionPolicy("", 1000, 500, 200, 0.25, 0.1); err == nil {
		t.Fatalf("expected invalid compression policy")
	}

	// Converters
	now := time.Now().UTC()
	ent := &entity.LlmModelProfileVersionEntity{ID: "p1", Name: "GPT", Version: 0, CreatedAt: now, UpdatedAt: now}
	if resp := ModelProfileResponseFromEntity(ent); resp.Version != 1 || resp.ID != "p1" {
		t.Fatalf("ModelProfileResponseFromEntity unexpected: %+v", resp)
	}
	if snap := ModelSnapshotFromEntity(ent); snap.Version != 1 || snap.ID != "p1" {
		t.Fatalf("ModelSnapshotFromEntity unexpected: %+v", snap)
	}
	if cpEmpty := CompressionPolicyResponseFromEntity(nil); cpEmpty.ID != nil {
		t.Fatalf("expected empty CompressionPolicyResponse")
	}
	cp := CompressionPolicyResponseFromEntity(&entity.LlmCompressionPolicyVersionEntity{ID: "cp1", CompressionModelProfileID: "p1", CreatedAt: now})
	if cp.ID == nil || *cp.ID != "cp1" {
		t.Fatalf("CompressionPolicyResponseFromEntity unexpected: %+v", cp)
	}
}
