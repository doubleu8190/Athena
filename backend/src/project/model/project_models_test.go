package model

import (
	"testing"
	"time"

	"athena-golang/src/project/entity"
)

func TestProjectModels(t *testing.T) {
	for _, bad := range []string{"{bad", `{"name":123}`, `{"description":1}`, `{"instructions":1}`, `{"default_skill_ids":"x"}`, `{"unknown":1}`} {
		if _, err := ParseProjectUpdateRequest([]byte(bad)); err == nil {
			t.Fatalf("expected error for %s", bad)
		}
	}
	req, err := ParseProjectUpdateRequest([]byte(`{"name":"P1","description":"D","instructions":"I","default_skill_ids":["s1"]}`))
	if err != nil || !req.HasAnyField() || *req.Name != "P1" || len(req.DefaultSkillIDs) != 1 {
		t.Fatalf("ParseProjectUpdateRequest failed: %+v %v", req, err)
	}
	reqNull, err := ParseProjectUpdateRequest([]byte(`{"name":null,"description":null,"instructions":null,"default_skill_ids":null}`))
	if err != nil || !reqNull.HasAnyField() || reqNull.Name != nil {
		t.Fatalf("null parse failed: %+v %v", reqNull, err)
	}
	empty, err := ParseProjectUpdateRequest([]byte(`{}`))
	if err != nil || empty.HasAnyField() {
		t.Fatalf("empty parse unexpected")
	}
	resp := ProjectResponseFromEntity(&entity.ProjectEntity{ID: "p1", Name: "N", CreatedAt: time.Now(), UpdatedAt: time.Now()})
	if resp.ID != "p1" || resp.DefaultSkillIDs == nil {
		t.Fatalf("ProjectResponseFromEntity unexpected: %+v", resp)
	}
}
