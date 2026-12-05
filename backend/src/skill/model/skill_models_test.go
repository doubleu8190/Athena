package model

import (
	"testing"
	"time"

	"athena-golang/src/config/typehandler"
	"athena-golang/src/skill/entity"
)

func TestSkillModelsFromEntity(t *testing.T) {
	if got := SkillVersionResponseFromEntity(nil); got.ID != "" {
		t.Fatalf("expected empty response for nil")
	}
	now := time.Now().UTC()
	lbl, sha, cb, py, ec := "v1", "abc", "u1", "3.11", "err"
	v := &entity.SkillVersionEntity{
		ID:            "v1",
		SkillID:       "s1",
		Ordinal:       1,
		Label:         &lbl,
		Guide:         "guide",
		Manifest:      typehandler.JSONMap{"slug": "my-skill", "name": "My Skill", "description": "desc"},
		PackageSHA256: &sha,
		CreatedBy:     &cb,
		CreatedAt:     now,
	}
	vr := SkillVersionResponseFromEntity(v)
	if vr.ID != "v1" || vr.Slug != "my-skill" || vr.Name != "My Skill" || len(vr.Scripts) != 0 || len(vr.Files) != 0 || len(vr.DependencyRequirements) != 0 {
		t.Fatalf("unexpected SkillVersionResponse: %+v", vr)
	}

	v2 := &entity.SkillVersionEntity{
		ID:                     "v2",
		Manifest:               typehandler.JSONMap{"scripts": []any{"scripts/a.py"}, "files": []any{"SKILL.md"}},
		DependencyRequirements: typehandler.StringList{"requests==2.31.0"},
		DependencyCheck:        typehandler.JSONMap{"status": "satisfied"},
	}
	vr2 := SkillVersionResponseFromEntity(v2)
	if len(vr2.Scripts) != 1 || len(vr2.Files) != 1 || len(vr2.Dependencies) != 1 {
		t.Fatalf("unexpected SkillVersionResponse v2: %+v", vr2)
	}

	e := &entity.SkillExecutionEntity{
		ID:               "exec1",
		RunID:            "r1",
		SessionID:        "s1",
		ToolCallRecordID: "tc1",
		SkillID:          "sk1",
		SkillVersionID:   "v1",
		ScriptPath:       "scripts/a.py",
		ParametersSHA256: "h1",
		PythonVersion:    &py,
		Status:           "succeeded",
		LogTruncated:     true,
		ErrorCode:        &ec,
		CreatedAt:        now,
		FinishedAt:       &now,
	}
	er := SkillExecutionResponseFromEntity(e)
	if er.ID != "exec1" || len(er.InputFileIDs) != 0 || len(er.ResultArtifacts) != 0 || !er.LogTruncated {
		t.Fatalf("unexpected SkillExecutionResponse: %+v", er)
	}
}
