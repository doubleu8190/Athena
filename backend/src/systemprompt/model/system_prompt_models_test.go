package model

import (
	"testing"
	"time"

	"athena-golang/src/systemprompt/entity"
)

func TestSystemPromptModels(t *testing.T) {
	e := &entity.SystemPromptVersionEntity{ID: "v1", Kind: "main", Content: "hi", CreatedAt: time.Now()}
	if r := VersionResponseFromEntity(e); r.ID != "v1" || r.Content != "hi" {
		t.Fatalf("VersionResponseFromEntity unexpected")
	}
	if s := VersionSummaryFromEntity(e); s.ID != "v1" || s.Kind != "main" {
		t.Fatalf("VersionSummaryFromEntity unexpected")
	}
}
