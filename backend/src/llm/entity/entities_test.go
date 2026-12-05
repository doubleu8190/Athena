package entity

import "testing"

func TestLlmEntityTableNames(t *testing.T) {
	if (LlmModelProfileVersionEntity{}).TableName() != "llm_model_profile_versions" {
		t.Fatalf("unexpected table name")
	}
	if (LlmDefaultModelProfileEntity{}).TableName() != "llm_default_model_profile" {
		t.Fatalf("unexpected table name")
	}
	if (LlmCompressionPolicyVersionEntity{}).TableName() != "llm_compression_policy_versions" {
		t.Fatalf("unexpected table name")
	}
	if (LlmCurrentCompressionPolicyEntity{}).TableName() != "llm_current_compression_policy" {
		t.Fatalf("unexpected table name")
	}
}
