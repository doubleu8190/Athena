package runtime

import (
	"testing"

	"athena-golang/src/config"
)

func TestBuiltinToolIDConstants(t *testing.T) {
	if SessionFileListToolID != "builtin_session_file_list" {
		t.Fatalf("unexpected SessionFileListToolID: %s", SessionFileListToolID)
	}
	if SessionFileReadToolID != "builtin_session_file_read" {
		t.Fatalf("unexpected SessionFileReadToolID: %s", SessionFileReadToolID)
	}
	if RequestUserInputToolID != "builtin_request_user_input" {
		t.Fatalf("unexpected RequestUserInputToolID: %s", RequestUserInputToolID)
	}
	if DispatchSubagentsToolID != "builtin_dispatch_subagents" {
		t.Fatalf("unexpected DispatchSubagentsToolID: %s", DispatchSubagentsToolID)
	}
}

func TestValidateToolArguments(t *testing.T) {
	schema := map[string]any{
		"type": "object",
		"properties": map[string]any{
			"query": map[string]any{
				"type":             "string",
				"pattern":          "[unclosed-regex",
				"exclusiveMinimum": true,
			},
		},
		"required": []string{"query"},
	}
	if err := ValidateToolArguments(schema, map[string]any{"query": "hello"}); err != nil {
		t.Fatalf("expected valid args after schema normalization, got err=%v", err)
	}
	if err := ValidateToolArguments(schema, map[string]any{}); err == nil {
		t.Fatalf("expected validation error for missing required field")
	}
}

func TestProjectSchemaForModelHidesIdentityBoundParams(t *testing.T) {
	props := config.LoadFromEnv()
	raw := map[string]any{
		"type": "object",
		"properties": map[string]any{
			"operator_no": map[string]any{"type": "string"},
			"reason":      map[string]any{"type": "string"},
		},
		"required": []any{"operator_no", "reason"},
	}
	projected := ProjectSchemaForModel(props, raw)
	propsMap := projected["properties"].(map[string]any)
	if _, exists := propsMap["operator_no"]; exists {
		t.Fatalf("expected operator_no hidden from model schema")
	}
	if _, exists := propsMap["reason"]; !exists {
		t.Fatalf("expected reason preserved in model schema")
	}
	reqList := projected["required"].([]any)
	if len(reqList) != 1 || reqList[0] != "reason" {
		t.Fatalf("expected required=[reason], got %v", reqList)
	}
}
