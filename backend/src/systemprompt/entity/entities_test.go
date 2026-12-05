package entity

import "testing"

func TestSystemPromptEntityTableNames(t *testing.T) {
	if (SystemPromptSettingEntity{}).TableName() != "system_prompt_settings" {
		t.Fatalf("unexpected table name")
	}
	if (SystemPromptVersionEntity{}).TableName() != "system_prompt_versions" {
		t.Fatalf("unexpected table name")
	}
}
