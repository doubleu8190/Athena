package entity

import "testing"

func TestSkillEntityTableNames(t *testing.T) {
	if (SkillEntity{}).TableName() != "skills" {
		t.Fatalf("unexpected SkillEntity table name")
	}
	if (SkillVersionEntity{}).TableName() != "skill_versions" {
		t.Fatalf("unexpected SkillVersionEntity table name")
	}
	if (SkillExecutionEntity{}).TableName() != "skill_executions" {
		t.Fatalf("unexpected SkillExecutionEntity table name")
	}
}
