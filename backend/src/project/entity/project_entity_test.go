package entity

import "testing"

func TestProjectEntityTableName(t *testing.T) {
	if (ProjectEntity{}).TableName() != "projects" {
		t.Fatalf("unexpected table name")
	}
}
