package org

import "testing"

func TestMockSeedSpecsConsistency(t *testing.T) {
	depts := MockDepartments()
	if len(depts) != 5 {
		t.Fatalf("expected 5 mock departments, got %d", len(depts))
	}
	users := MockUserSpecs()
	if len(users) != 6 {
		t.Fatalf("expected 6 mock users, got %d", len(users))
	}
	scopes := MockAdminScopes()
	if len(scopes) != 2 {
		t.Fatalf("expected 2 mock admin scopes, got %d", len(scopes))
	}
}
