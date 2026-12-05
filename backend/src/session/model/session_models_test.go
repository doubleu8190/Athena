package model

import (
	"testing"
	"time"

	"athena-golang/src/session/entity"
)

func TestSessionModels(t *testing.T) {
	for _, bad := range []string{"{bad", `{"title":1}`, `{"project_id":1}`, `{"unknown":1}`} {
		if _, err := ParseSessionUpdateRequest([]byte(bad)); err == nil {
			t.Fatalf("expected error for %s", bad)
		}
	}
	req, err := ParseSessionUpdateRequest([]byte(`{"title":"T1","project_id":"p1"}`))
	if err != nil || !req.HasAnyField() || *req.Title != "T1" || *req.ProjectID != "p1" {
		t.Fatalf("ParseSessionUpdateRequest failed: %+v %v", req, err)
	}
	reqNull, err := ParseSessionUpdateRequest([]byte(`{"title":null,"project_id":null}`))
	if err != nil || !reqNull.HasAnyField() || reqNull.Title != nil {
		t.Fatalf("null parse failed")
	}
	resp := SessionResponseFromEntity(&entity.SessionEntity{ID: "s1", LastMessageSequence: 3, CreatedAt: time.Now(), UpdatedAt: time.Now()})
	if resp.ID != "s1" || resp.LastMessageSequence != 3 {
		t.Fatalf("SessionResponseFromEntity unexpected")
	}
}
