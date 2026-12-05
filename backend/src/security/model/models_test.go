package model

import "testing"

func TestUserRole(t *testing.T) {
	for _, tc := range []struct {
		raw   string
		want  UserRole
		valid bool
	}{
		{"super_admin", UserRoleSuperAdmin, true},
		{"dept_admin", UserRoleDeptAdmin, true},
		{"member", UserRoleMember, true},
		{"unknown", "", false},
	} {
		got, err := ParseUserRole(tc.raw)
		if (err == nil) != tc.valid {
			t.Fatalf("ParseUserRole(%q) err=%v", tc.raw, err)
		}
		if tc.valid && (got != tc.want || got.Value() != tc.raw) {
			t.Fatalf("ParseUserRole(%q) = %q", tc.raw, got)
		}
	}
}
