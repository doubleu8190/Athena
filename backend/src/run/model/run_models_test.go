package model

import (
	"testing"
	"time"

	"athena-golang/src/config/typehandler"
	"athena-golang/src/run/entity"
)

func TestRunModelsFromEntity(t *testing.T) {
	now := time.Now().UTC()
	end := now.Add(150 * time.Millisecond)

	r := &entity.RunEntity{ID: "r1", SessionID: "s1", Status: "queued", CreatedAt: now, UpdatedAt: now}
	rr := RunResponseFromEntity(r)
	if rr.ID != "r1" || len(rr.InputFileIDs) != 0 || len(rr.KnowledgeBaseIDs) != 0 || rr.Usage == nil {
		t.Fatalf("unexpected RunResponse: %+v", rr)
	}

	ev := &entity.RunEventEntity{ID: "e1", RunID: "r1", Sequence: 1, Type: "started", Payload: typehandler.JSONMap{"k": "v"}, CreatedAt: now}
	evr := RunEventResponseFromEntity(ev)
	if evr.ID != "e1" || evr.Sequence != 1 || evr.Payload["k"] != "v" {
		t.Fatalf("unexpected RunEventResponse: %+v", evr)
	}

	tc := &entity.RunToolCallEntity{
		ID: "tc1", RunID: "r1", ToolCallID: "call1", Ordinal: 1, Round: 1,
		ToolID: "t1", ToolKind: "builtin", ModelName: "list_session_files",
		Status: "completed", StartedAt: &now, FinishedAt: &end,
	}
	tcr := RunToolCallResponseFromEntity(tc)
	if tcr.ID != "tc1" || tcr.DurationMs == nil || *tcr.DurationMs != 150 {
		t.Fatalf("unexpected RunToolCallResponse: %+v", tcr)
	}
}
