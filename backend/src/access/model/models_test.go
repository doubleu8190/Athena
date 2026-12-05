package model

import "testing"

func TestAccessModels(t *testing.T) {
	for _, tc := range []struct {
		raw   string
		want  VisibilityScope
		valid bool
	}{
		{"company", VisibilityScopeCompany, true},
		{"department", VisibilityScopeDepartment, true},
		{"personal", VisibilityScopePersonal, true},
		{"invalid", "", false},
	} {
		got, err := ParseVisibilityScope(tc.raw)
		if (err == nil) != tc.valid {
			t.Fatalf("ParseVisibilityScope(%q) err=%v, want valid=%v", tc.raw, err, tc.valid)
		}
		if tc.valid && (got != tc.want || got.Value() != tc.raw) {
			t.Fatalf("ParseVisibilityScope(%q) = %q, Value=%q", tc.raw, got, got.Value())
		}
	}

	for _, tc := range []struct {
		raw        string
		want       ResourceType
		valid      bool
		personal   bool
		deptManage bool
	}{
		{"knowledge_base", ResourceTypeKnowledgeBase, true, true, true},
		{"skill", ResourceTypeSkill, true, true, true},
		{"mcp_server", ResourceTypeMCPServer, true, false, false},
		{"subagent", ResourceTypeSubagent, true, false, false},
		{"other", "", false, false, false},
	} {
		got, err := ParseResourceType(tc.raw)
		if (err == nil) != tc.valid {
			t.Fatalf("ParseResourceType(%q) err=%v, want valid=%v", tc.raw, err, tc.valid)
		}
		if tc.valid {
			if got != tc.want || got.Value() != tc.raw {
				t.Fatalf("ParseResourceType(%q) = %q", tc.raw, got)
			}
			if got.SupportsPersonalScope() != tc.personal {
				t.Fatalf("%q SupportsPersonalScope = %v, want %v", got, got.SupportsPersonalScope(), tc.personal)
			}
			if got.IsDeptAdminManageable() != tc.deptManage {
				t.Fatalf("%q IsDeptAdminManageable = %v, want %v", got, got.IsDeptAdminManageable(), tc.deptManage)
			}
		}
	}

	for _, tc := range []struct {
		raw   string
		want  GrantTargetType
		valid bool
	}{
		{"department", GrantTargetTypeDepartment, true},
		{"role", GrantTargetTypeRole, true},
		{"user", "", false},
	} {
		got, err := ParseGrantTargetType(tc.raw)
		if (err == nil) != tc.valid {
			t.Fatalf("ParseGrantTargetType(%q) err=%v, want valid=%v", tc.raw, err, tc.valid)
		}
		if tc.valid && (got != tc.want || got.Value() != tc.raw) {
			t.Fatalf("ParseGrantTargetType(%q) = %q", tc.raw, got)
		}
	}
}
