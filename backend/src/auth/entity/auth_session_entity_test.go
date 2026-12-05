package entity

import "testing"

func TestAuthSessionEntityTableName(t *testing.T) {
	if got := (AuthSessionEntity{}).TableName(); got != "auth_sessions" {
		t.Fatalf("TableName() = %q", got)
	}
}
