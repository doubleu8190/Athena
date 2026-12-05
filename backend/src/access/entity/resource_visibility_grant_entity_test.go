package entity

import "testing"

func TestResourceVisibilityGrantEntityTableName(t *testing.T) {
	var e ResourceVisibilityGrantEntity
	if got := e.TableName(); got != "resource_visibility_grants" {
		t.Fatalf("TableName() = %q, want resource_visibility_grants", got)
	}
}
