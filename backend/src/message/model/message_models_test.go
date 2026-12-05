package model

import (
	"testing"
	"time"

	"athena-golang/src/message/entity"
)

func TestMessageModels(t *testing.T) {
	now := time.Now().UTC()
	resp := ConversationMessageResponseFromEntity(&entity.ConversationMessageEntity{
		ID: "m1", SessionID: "s1", Role: "assistant", Status: "completed", Sequence: 2, CreatedAt: now, HasReasoning: true,
	})
	if resp.ID != "m1" || resp.Parts == nil || !resp.HasReasoning {
		t.Fatalf("ConversationMessageResponseFromEntity unexpected: %+v", resp)
	}
}
