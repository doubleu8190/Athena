package model

import (
	"testing"
	"time"

	"athena-golang/src/subagent/entity"
)

func TestSubagentModels(t *testing.T) {
	now := time.Now().UTC()
	resp := SubagentResponseFromEntity(&entity.SubagentEntity{
		ID: "sa1", Slug: "research", Name: "Research", CreatedAt: now, UpdatedAt: now,
	}, nil)
	if resp.ID != "sa1" || resp.AllowedToolIDs == nil || resp.VisibilityGrants == nil {
		t.Fatalf("SubagentResponseFromEntity unexpected: %+v", resp)
	}
}
