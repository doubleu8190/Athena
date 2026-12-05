package entity

import "testing"

func TestSessionEntityTableName(t *testing.T) {
	if (SessionEntity{}).TableName() != "sessions" {
		t.Fatalf("unexpected table name")
	}
}
