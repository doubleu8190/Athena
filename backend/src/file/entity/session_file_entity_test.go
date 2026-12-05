package entity

import "testing"

func TestSessionFileEntityTableName(t *testing.T) {
	if (SessionFileEntity{}).TableName() != "session_files" {
		t.Fatalf("unexpected table name")
	}
}
