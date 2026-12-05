package entity

import "testing"

func TestSubagentEntityTableName(t *testing.T) {
	if (SubagentEntity{}).TableName() != "subagents" {
		t.Fatalf("unexpected table name")
	}
}
