package entity

import "testing"

func TestPreferenceEntityTableNames(t *testing.T) {
	if (UserMemoryEntity{}).TableName() != "user_memories" {
		t.Fatalf("unexpected table name")
	}
	if (UserWorkProfileEntity{}).TableName() != "user_work_profiles" {
		t.Fatalf("unexpected table name")
	}
}
